package com.lagradost.cloudstream3.services

import android.Manifest
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import android.os.Build.VERSION.SDK_INT
import android.os.IBinder
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.PendingIntentCompat
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.MainActivity.Companion.lastError
import com.lagradost.cloudstream3.MainActivity.Companion.setLastError
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.debugAssert
import com.lagradost.cloudstream3.mvvm.debugWarning
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.utils.AppContextUtils.createNotificationChannel
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.UIHelper.colorFromAttribute
import com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.KEY_RESUME_IN_QUEUE
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.KEY_RESUME_PACKAGES
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.downloadEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.system.measureTimeMillis
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class DownloadQueueService : Service() {
    companion object {
        const val TAG = "DownloadQueueService"
        const val DOWNLOAD_QUEUE_CHANNEL_ID = "cloudstream3.download.queue"
        const val DOWNLOAD_QUEUE_CHANNEL_NAME = "Download queue service"
        const val DOWNLOAD_QUEUE_CHANNEL_DESCRIPTION = "App download queue notification."
        const val DOWNLOAD_QUEUE_NOTIFICATION_ID = 917194232 // Random unique
        @Volatile
        var isRunning = false

        // Audit-4 #2: the currently active queue collector, shared
        // across service instances so a restarted instance can
        // cancel the collector its predecessor left behind.
        @Volatile
        var activeQueueJob: Job? = null

        fun getIntent(
            context: Context,
        ): Intent {
            return Intent(context, DownloadQueueService::class.java)
        }

        private val _downloadInstances: MutableStateFlow<List<VideoDownloadManager.EpisodeDownloadInstance>> =
            MutableStateFlow(emptyList())

        /** Flow of all active downloads, not queued. May temporarily contain completed or failed EpisodeDownloadInstances.
         * Completed or failed instances are automatically removed by the download queue service.
         *
         */
        val downloadInstances: StateFlow<List<VideoDownloadManager.EpisodeDownloadInstance>> =
            _downloadInstances

        private val totalDownloadFlow =
            downloadInstances.combine(DownloadQueueManager.queue) { instances, queue ->
                instances to queue
            }
                .combine(VideoDownloadManager.currentDownloads) { (instances, queue), currentDownloads ->
                    Triple(instances, queue, currentDownloads)
                }
    }


    private val baseNotification by lazy {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent =
            PendingIntentCompat.getActivity(this, 0, intent, 0, false)

        val activeDownloads = resources.getQuantityString(R.plurals.downloads_active, 0).format(0)
        val activeQueue = resources.getQuantityString(R.plurals.downloads_queued, 0).format(0)

        NotificationCompat.Builder(this, DOWNLOAD_QUEUE_CHANNEL_ID)
            .setOngoing(true) // Make it persistent
            .setAutoCancel(false)
            .setColorized(false)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            // If low priority then the notification might not show :(
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setColor(this.colorFromAttribute(R.attr.colorPrimary))
            .setContentText(activeDownloads)
            .setSubText(activeQueue)
            .setContentIntent(pendingIntent)
            .setSmallIcon(R.drawable.download_icon_load)
    }


    private fun updateNotification(context: Context, downloads: Int, queued: Int) {
        // Audit-23 #11: POST_NOTIFICATIONS exists only on
        // API 33+; below that the check always reads DENIED
        // and no download notification ever posted.
        if (SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) return

        val activeDownloads =
            resources.getQuantityString(R.plurals.downloads_active, downloads).format(downloads)
        val activeQueue =
            resources.getQuantityString(R.plurals.downloads_queued, queued).format(queued)

        // Audit-29 B#25: the shared builder is mutated from the
        // IO collector and built from tryStartForeground on the
        // main thread; NotificationCompat.Builder is not
        // thread-safe. Serialize mutate+build.
        val newNotification = synchronized(baseNotification) {
            baseNotification
                .setContentText(activeDownloads)
                .setSubText(activeQueue)
                .build()
        }

        safe {
            NotificationManagerCompat.from(context)
                .notify(DOWNLOAD_QUEUE_NOTIFICATION_ID, newNotification)
        }
    }

    // We always need to listen to events, even before the download is launched.
    // Stopping link loading is an event which can trigger before downloading.
    val downloadEventListener = { event: Pair<Int, VideoDownloadManager.DownloadActionType> ->
        when (event.second) {
            VideoDownloadManager.DownloadActionType.Stop -> {
                removeKey(KEY_RESUME_PACKAGES, event.first.toString())
                removeKey(KEY_RESUME_IN_QUEUE, event.first.toString())
                DownloadQueueManager.cancelDownload(event.first)
            }

            else -> {}
        }
    }

    // Audit-4 #2: the queue collector job, kept in a field so
    // onDestroy can cancel it (it used to be an onCreate local).
    private var queueJob: Job? = null

    @OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
    override fun onCreate() {
        isRunning = true
        val context: Context = this // To make code more readable

        Log.d(TAG, "Download queue service started.")
        this.createNotificationChannel(
            DOWNLOAD_QUEUE_CHANNEL_ID,
            DOWNLOAD_QUEUE_CHANNEL_NAME,
            DOWNLOAD_QUEUE_CHANNEL_DESCRIPTION
        )
        if (!tryStartForeground()) {
            isRunning = false
            stopSelf()
            return
        }

        downloadEvent += downloadEventListener

        // Audit-25 #19: a START_STICKY restart recreates this
        // service without MainActivity, so DownloadQueueManager
        // .init() never ran and downloads that were active at
        // process death — registered only in KEY_RESUME_IN_QUEUE,
        // already popped from the persisted queue — were stranded
        // forever. Init here merges them back into the queue;
        // it is idempotent when MainActivity also calls it.
        DownloadQueueManager.init(context)

        // Audit-4 #2: cancel any collector a previous instance of
        // this service left behind before starting a new one. The
        // collector runs on a detached ioSafe scope and its only
        // brake was takeWhile { isRunning } — a shared companion
        // flag that a sticky restart flips back to true — so the
        // old collector woke up next to its replacement and both
        // raced to pop and start the same queued episodes.
        launchQueueCollector(context)
    }


    @OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
    private fun launchQueueCollector(context: Context) {
    activeQueueJob?.cancel()
    val myJob = ioSafe {
        // Ensure this is up to date to prevent race conditions with MainActivity launches
        setLastError(context)
        // Early return, to prevent waiting for plugins in safe mode.
        // Audit-27: check safe mode itself, not only lastError —
        // the safe-mode file alone left this collector popping
        // the persisted queue and downloading plugin-less,
        // even though DownloadQueueManager.init() refused.
        if (PluginManager.isSafeMode()) return@ioSafe

        // Audit-26 #3: a sticky restart has no MainActivity, so
        // the old fire-and-forget request no-oped and this
        // collector then polled flags nobody would set for the
        // full 15s before starting downloads provider-less.
        // Load directly with the service context, bounded by
        // the same 15s cap (never linger past it).
        val timeout = 15.seconds
        val timeTaken = withTimeoutOrNull(timeout) {
            measureTimeMillis {
                PluginManager
                    .___DO_NOT_CALL_FROM_A_PLUGIN_ensureDeferredPluginsLoaded(context)
            }
        }

        debugWarning({ timeTaken == null || timeTaken > 3_000 }, {
            "Abnormally long downloader startup time of: ${timeTaken ?: timeout.inWholeMilliseconds}ms"
        })
        debugAssert({ timeTaken == null }, { "Downloader startup should not time out" })

        totalDownloadFlow
            .debounce { (instances, queue) ->
                // Filter away incorrect transient queue states.
                // For example when we pop the queue and add a download instance there exists a transient state where
                // there is no queue and no download instances (leading to an early exit)
                if (instances.isEmpty() && queue.isEmpty()) {
                    500.milliseconds
                } else {
                    0.milliseconds
                }
            }
            .takeWhile { (instances, queue) ->
                // Stop if destroyed
                isRunning
                        // Audit-26 #24: run while there is a
                        // queue or a NON-PAUSED instance. A paused
                        // download used to hold the foreground
                        // service (and its notification) forever;
                        // its resume registration survives, and
                        // Resume restarts this service via
                        // DownloadQueueManager.ensureQueueService.
                        // Audit-27: a terminal PAUSED instance
                        // must also keep the collector alive
                        // for one pass — takeWhile ending here
                        // meant collect() never filtered it
                        // out, it stayed in downloadInstances
                        // forever, and add() refused to ever
                        // re-queue the episode.
                        && (instances.any {
                            !it.isPaused || it.isCompleted || it.isFailed ||
                                it.isCancelled || it.isSuperseded
                        } || queue.isNotEmpty())
                        // Run as long as there are no app crashes
                        // and safe mode stays off (Audit-27:
                        // enabling it mid-run must also stop
                        // popping new downloads).
                        && lastError == null
                        && !PluginManager.isSafeMode()
            }
            .collect { (_, queue, currentDownloads) ->
                // Remove completed or failed
                val newInstances = _downloadInstances.updateAndGet { currentInstances ->
                    currentInstances.filterNot {
                        it.isCompleted || it.isFailed || it.isCancelled || it.isSuperseded
                    }
                }

                val maxDownloads = VideoDownloadManager.maxConcurrentDownloads(context)
                // Audit-26 #24: paused instances do not hold a
                // concurrency slot — queued downloads proceed
                // while one sits paused.
                val currentInstanceCount = newInstances.count { !it.isPaused }

                val newDownloads = minOf(
                    // Cannot exceed the max downloads
                    maxOf(0, maxDownloads - currentInstanceCount),
                    // Cannot start more downloads than the queue size
                    queue.size
                )

                // Audit-25 #19: fill every free slot in this
                // pass. Popping only one per emission relied on
                // the instance-list update re-emitting, but
                // StateFlow conflation could merge that emission
                // with the next queue change and leave free slots
                // idle with a non-empty queue (stranded until
                // some unrelated queue event).
                repeat(newDownloads) {
                    // Fork fix (audit #23): StateFlow.update may run
                    // its lambda more than once under contention, so
                    // side effects must not live inside it; a retry
                    // could pop and start a download that is then
                    // never tracked in downloadInstances.
                    // Audit-16 #12 + Audit-27 #10: register
                    // BEFORE starting, inside the queue lock
                    // popQueue holds — a stop or re-add in
                    // the old pop-to-register gap found the
                    // episode nowhere and was lost/duplicated.
                    val downloadInstance = DownloadQueueManager.popQueue(context) { instance ->
                        _downloadInstances.update { instances ->
                            instances + instance
                        }
                    } ?: return@repeat
                    downloadInstance.startDownload()
                }

                // Audit-25 #19: filtering completed instances
                // above can leave both lists empty with no
                // further emission coming — takeWhile never
                // re-evaluates and the collector (and foreground
                // service) hung forever. Re-emit the queue so
                // the debounced takeWhile can end the collector;
                // a download queued during the debounce window
                // re-emits non-empty and keeps it alive.
                // Audit-27: also re-emit when only paused
                // instances remain (terminal ones were just
                // filtered above), so takeWhile can end the
                // collector instead of holding the FGS.
                if (newInstances.none { !it.isPaused } &&
                    DownloadQueueManager.queue.value.isEmpty()
                ) {
                    DownloadQueueManager.forceRefreshQueue()
                }

                // The downloads actually displayed to the user with a notification
                // Audit-29 B#29: counts came from the pre-pop
                // snapshot — just-started downloads still counted
                // as queued (and not as active) until the next
                // emission. Read the post-pop state.
                val liveInstances = _downloadInstances.value
                val currentVisualDownloads =
                    currentDownloads.size + liveInstances.count {
                        !it.isPaused &&
                            currentDownloads.contains(it.downloadQueueWrapper.id)
                                .not()
                    }
                // Just the queue
                val currentVisualQueue = DownloadQueueManager.queue.value.size

                updateNotification(context, currentVisualDownloads, currentVisualQueue)
            }
    }

    queueJob = myJob
    activeQueueJob = myJob

    // Stop self when the collector ends — unless work arrived
    // while it was draining (Audit-5 #10).
    myJob.invokeOnCompletion { throwable ->
        if (throwable != null &&
            throwable !is kotlinx.coroutines.CancellationException
        ) {
            logError(throwable)
        }
        safe {
            // Audit-5 #10: the collector ends when the queue
            // drains, but isRunning stays true until onDestroy,
            // and startQueueService() trusts that flag — so a
            // download queued in the stopSelf-to-onDestroy gap
            // was accepted into the persisted queue yet never
            // started until the next app launch. If work is
            // waiting at completion time, relaunch the collector
            // instead of stopping.
            //
            // Audit-6 #1: the Audit-5 handler fired for EVERY
            // completion, including cancellation — and a cancelled
            // job was cancelled on purpose. onDestroy cancels
            // while the persisted queue is still non-empty, so
            // the handler relaunched a collector bound to the
            // dead service; takeWhile { isRunning } ended it at
            // once, its handler relaunched again — an endless
            // launch/complete loop draining the STB. A successor
            // instance's launch also cancels the old job, and the
            // old handler then cancelled the SUCCESSOR's
            // collector via launchQueueCollector's unconditional
            // activeQueueJob cancel. Only a natural completion of
            // the still-active collector of a still-running
            // service may decide what happens next; cancellation
            // means the canceller already decided.
            if (isRunning && activeQueueJob === myJob) {
                when {
                    // Audit-27: never relaunch into safe mode;
                    // the collector would return at once and
                    // this handler would relaunch it forever.
                    throwable == null && lastError == null &&
                        !PluginManager.isSafeMode() &&
                        (DownloadQueueManager.queue.value.isNotEmpty() ||
                            _downloadInstances.value.any { !it.isPaused }) ->
                        launchQueueCollector(context)

                    throwable !is kotlinx.coroutines.CancellationException ->
                        stopSelf()
                    // Cancellation: do nothing — onDestroy or the
                    // successor's launch owns what happens next.
                }
            }
        }
    }
    }

    override fun onDestroy() {
        Log.d(TAG, "Download queue service stopped.")
        // Audit-4 #2: actually stop this instance's collector
        // instead of relying on the shared isRunning flag.
        queueJob?.cancel()
        val wasActive = activeQueueJob === queueJob
        if (wasActive) {
            activeQueueJob = null
        }
        queueJob = null
        downloadEvent -= downloadEventListener
        // Audit-29 B#24: a predecessor's onDestroy landing after
        // its successor started flipped the shared flag and the
        // successor's takeWhile { isRunning } killed its
        // collector. Only the active instance clears it.
        if (wasActive || activeQueueJob == null) {
            isRunning = false
        }
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Audit-27 #9: a fresh intent can land on this same
        // instance after handleTimeout() ran but before
        // onDestroy. timeoutHandled stayed true (a second
        // system timeout was then ignored) and isRunning
        // stayed false, so the revived collector's takeWhile
        // ended it at once, the queue never drained, and the
        // foreground service hung with nobody stopping it.
        // A new start command is new work: reset both.
        timeoutHandled = false
        isRunning = true
        // Audit-25 #19: startQueueService() now re-sends the
        // intent when the collector died but the service was
        // not destroyed yet (the stopSelf-to-onDestroy gap, or
        // a collector that ended while isRunning stayed true).
        // Revive the collector here; onCreate is not called
        // again for a running service. startForeground must
        // also answer every startForegroundService() call.
        if (!tryStartForeground()) {
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }
        if (queueJob?.isActive != true) {
            launchQueueCollector(this)
            DownloadQueueManager.init(this)
        }
        return START_STICKY // We want the service restarted if its killed
    }

    // Audit-27: startForeground itself can throw (FGS type
    // restrictions / exhausted dataSync budget); crashing
    // the service process helps nobody. Log it, report
    // failure, and let the caller stop cleanly — the queue
    // stays persisted for the next attempt.
    private fun tryStartForeground(): Boolean {
        return try {
            val notification = synchronized(baseNotification) {
                baseNotification.build()
            }
            if (SDK_INT >= 29) {
                startForeground(
                    DOWNLOAD_QUEUE_NOTIFICATION_ID,
                    notification,
                    FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(
                    DOWNLOAD_QUEUE_NOTIFICATION_ID,
                    notification
                )
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start foreground service", t)
            false
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // Audit-26 #29: the old onTimeout only stopSelf()'d. The
    // download jobs live on detached ioSafe scopes, so they
    // kept running without a foreground service until the
    // process was killed mid-write, and the collector's
    // completion handler could relaunch against the dying
    // service. On timeout: pause every active instance (their
    // resume registrations stay persisted, so the next launch
    // or a manual Resume continues them), stop the collector,
    // and stop the service — all synchronously, inside the
    // short window the system grants before it kills us.
    @Volatile
    private var timeoutHandled = false

    private fun handleTimeout(reason: String) {
        if (timeoutHandled) return
        timeoutHandled = true
        Log.e(TAG, "Service stopped due to timeout: $reason")
        safe {
            _downloadInstances.value.forEach { instance ->
                if (!instance.isPaused &&
                    !instance.isCompleted &&
                    !instance.isFailed &&
                    !instance.isCancelled
                ) {
                    downloadEvent.invoke(
                        instance.downloadQueueWrapper.id to
                            VideoDownloadManager.DownloadActionType.Pause
                    )
                }
            }
        }
        // Prevent the collector completion handler from
        // relaunching a collector for this dead service.
        isRunning = false
        queueJob?.cancel()
        if (activeQueueJob === queueJob) {
            activeQueueJob = null
        }
        queueJob = null
        if (SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    override fun onTimeout(reason: Int) {
        handleTimeout("reason=$reason")
    }

    // Android 15+ dataSync foreground-service timeout entry
    // point; the one-arg overload above is not the one the
    // system calls for the cumulative dataSync budget.
    @RequiresApi(35)
    override fun onTimeout(startId: Int, fgsType: Int) {
        handleTimeout("startId=$startId fgsType=$fgsType")
    }

}
