package com.lagradost.cloudstream3.utils.downloader


import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Build.VERSION.SDK_INT
import android.util.Log
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.PendingIntentCompat
import androidx.core.net.toUri
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.IDownloadableMinimum
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.Prerelease
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.launchSafe
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.services.DownloadQueueService
import com.lagradost.cloudstream3.services.VideoDownloadService
import com.lagradost.cloudstream3.ui.player.LOADTYPE_INAPP_DOWNLOAD
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.getLinkPriority
import com.lagradost.cloudstream3.ui.result.ExtractorSubtitleLink
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment
import com.lagradost.cloudstream3.utils.AppContextUtils.createNotificationChannel
import com.lagradost.cloudstream3.utils.AppContextUtils.sortSubs
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.DOWNLOAD_EPISODE_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DataStore.getFolderName
import com.lagradost.cloudstream3.utils.DataStore.getKeys
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.DataStore.removeKey
import com.lagradost.cloudstream3.utils.Event
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.M3u8Helper2
import com.lagradost.cloudstream3.utils.SubtitleHelper.fromTagToEnglishLanguageName
import com.lagradost.cloudstream3.utils.SubtitleUtils.deleteMatchingSubtitles
import com.lagradost.cloudstream3.utils.UIHelper.colorFromAttribute
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getBasePath
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getDefaultDir
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getFileName
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getFolder
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.sanitizeFilename
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.toFile
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.CreateNotificationMetadata
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadEpisodeMetadata
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadItem
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadResumePackage
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadStatus
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadedFileInfo
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadedFileInfoResult
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.LazyStreamDownloadResponse
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.StreamData
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadQueueWrapper
import com.lagradost.cloudstream3.utils.downloader.DownloadUtils.appendAndDontOverride
import com.lagradost.cloudstream3.utils.downloader.DownloadUtils.cancel
import com.lagradost.cloudstream3.utils.downloader.DownloadUtils.downloadSubtitle
import com.lagradost.cloudstream3.utils.downloader.DownloadUtils.getEstimatedTimeLeft
import com.lagradost.cloudstream3.utils.downloader.DownloadUtils.getImageBitmapFromUrl
import com.lagradost.cloudstream3.utils.downloader.DownloadUtils.join
import com.lagradost.cloudstream3.utils.txt
import com.lagradost.safefile.SafeFile
import com.lagradost.safefile.closeQuietly
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import com.lagradost.cloudstream3.ui.download.DOWNLOAD_NAVIGATE_TO

const val DOWNLOAD_CHANNEL_ID = "cloudstream3.general"
const val DOWNLOAD_CHANNEL_NAME = "Downloads"
const val DOWNLOAD_CHANNEL_DESCRIPT = "The download notification channel"

object VideoDownloadManager {
    // Audit-25 #38: coerce to the settings slider range
    // (1..10). A restored/corrupt pref of 0 stranded the
    // queue forever (no slot ever free) or made every
    // download invalid input; a huge value spawned that
    // many parallel jobs/connections.
    fun maxConcurrentDownloads(context: Context): Int =
        (PreferenceManager.getDefaultSharedPreferences(context)
            ?.getInt(context.getString(R.string.download_parallel_key), 3) ?: 3)
            .coerceIn(1, 10)

    private fun maxConcurrentConnections(context: Context): Int =
        (PreferenceManager.getDefaultSharedPreferences(context)
            ?.getInt(context.getString(R.string.download_concurrent_key), 3) ?: 3)
            .coerceIn(1, 10)

    // Audit-28 #4: paused instances do not hold a parallel
    // slot (Audit-26 #24), so a Resume used to restart at once
    // even when queued downloads had filled every slot —
    // exceeding the parallel limit. Resumed instances queue
    // here (FIFO) until a slot is actually free. The queue
    // collector counts a waiter as non-paused, so it does not
    // pop a queued download into the slot the waiter is
    // waiting for. Returns false when paused again/cancelled.
    private val resumeSlotLock = Any()
    private val resumeSlotWaiters = LinkedHashSet<Int>()

    private suspend fun awaitResumeSlot(
        context: Context,
        selfId: Int,
        isPaused: () -> Boolean,
        isCancelled: () -> Boolean,
    ): Boolean {
        synchronized(resumeSlotLock) { resumeSlotWaiters.add(selfId) }
        try {
            while (true) {
                if (isCancelled() || isPaused()) return false
                val granted = synchronized(resumeSlotLock) {
                    val activeOthers =
                        DownloadQueueService.downloadInstances.value.count {
                            it.downloadQueueWrapper.id !in resumeSlotWaiters &&
                                !it.isPaused && !it.isCompleted &&
                                !it.isFailed && !it.isCancelled &&
                                !it.isSuperseded
                        }
                    val first = resumeSlotWaiters.firstOrNull() == selfId
                    if (first && activeOthers < maxConcurrentDownloads(context)) {
                        resumeSlotWaiters.remove(selfId)
                        true
                    } else {
                        false
                    }
                }
                if (granted) return true
                delay(200)
            }
        } finally {
            synchronized(resumeSlotLock) { resumeSlotWaiters.remove(selfId) }
        }
    }

    private val _currentDownloads: MutableStateFlow<Set<Int>> = MutableStateFlow(emptySet())
    val currentDownloads: StateFlow<Set<Int>> = _currentDownloads

    const val TAG = "VDM"
    private const val DOWNLOAD_NOTIFICATION_TAG = "FROM_DOWNLOADER"

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/116.0.0.0 Safari/537.36"

    @get:DrawableRes
    val imgDone get() = R.drawable.rddone

    @get:DrawableRes
    val imgDownloading get() = R.drawable.rdload

    @get:DrawableRes
    val imgPaused get() = R.drawable.rdpause

    @get:DrawableRes
    val imgStopped get() = R.drawable.rderror

    @get:DrawableRes
    val imgError get() = R.drawable.rderror

    @get:DrawableRes
    val pressToPauseIcon get() = R.drawable.ic_baseline_pause_24

    @get:DrawableRes
    val pressToResumeIcon get() = R.drawable.ic_baseline_play_arrow_24

    @get:DrawableRes
    val pressToStopIcon get() = R.drawable.baseline_stop_24

    enum class DownloadType {
        IsPaused,
        IsDownloading,
        IsDone,
        IsFailed,
        IsStopped,
        IsPending
    }

    enum class DownloadActionType {
        Pause,
        Resume,
        Stop,
    }


    /** Invalid input, just skip to the next one as the same args will give the same error */
    private val DOWNLOAD_INVALID_INPUT =
        DownloadStatus(retrySame = false, tryNext = true, success = false)

    /** no need to try any other mirror as we have downloaded the file */
    private val DOWNLOAD_SUCCESS =
        DownloadStatus(retrySame = false, tryNext = false, success = true)

    /** the user pressed stop, so no need to download anything else */
    private val DOWNLOAD_STOPPED =
        DownloadStatus(retrySame = false, tryNext = false, success = true, stopped = true)

    /** the process failed due to some reason, so we retry and also try the next mirror */
    private val DOWNLOAD_FAILED = DownloadStatus(retrySame = true, tryNext = true, success = false)

    /** The download only downloaded partial. Audit-25 #1:
     * success must stay false — with success=true the retry in
     * downloadFromResume was the last chance and a second
     * partial failure was recorded as isCompleted, discarding
     * the resume package for a truncated >50MB file. tryNext
     * stays false: another mirror is a different file and must
     * not replace the partial prefix. */
    private val DOWNLOAD_PARTIAL_SUCCESS =
        DownloadStatus(retrySame = true, tryNext = false, success = false)

    /** 50MB minimum size */
    const val DOWNLOAD_PARTIAL_MIN_SIZE = 1_048_576L * 50L

    /** bad config, skip all mirrors as every call to download will have the same bad config */
    private val DOWNLOAD_BAD_CONFIG =
        DownloadStatus(retrySame = false, tryNext = false, success = false)

    // Audit-28 #4: pause releases the sockets and ends the
    // attempt as a kept partial; the instance retries the same
    // mirror through the resume path after Resume. That path
    // already restarts safely from zero when the server has no
    // Range support or the content validator changed, instead
    // of appending a full body onto the partial (corruption).
    private val DOWNLOAD_PAUSED = DownloadStatus(
        retrySame = true, tryNext = false, success = false, paused = true
    )

    const val KEY_RESUME_PACKAGES = "download_resume_2"
    const val KEY_DOWNLOAD_INFO = "download_info"

    /** A key to save all the downloads which have not yet started and those currently running, using [DownloadQueueWrapper]
     * [KEY_RESUME_PACKAGES] can store keys which should not be automatically queued, unlike this key.
     */
    const val KEY_RESUME_IN_QUEUE = "download_resume_queue_key"

    // Fork fix (audit #14): mutated from download coroutines, the
    // service and the UI at once; a plain HashMap can corrupt under
    // concurrent writes (the notify() comment even asked "TODO MUTEX?").
    val downloadStatus = java.util.concurrent.ConcurrentHashMap<Int, DownloadType>()
    val downloadStatusEvent = Event<Pair<Int, DownloadType>>()
    val downloadDeleteEvent = Event<Int>()
    val downloadEvent = Event<Pair<Int, DownloadActionType>>()
    val downloadProgressEvent = Event<Triple<Int, Long, Long>>()

    // Audit-27: notification builds suspend on the poster
    // fetch, so an IsDownloading/IsPending build started
    // before Done/Paused could finish after it and post
    // over the newer state (with Pause/Stop actions for a
    // finished download). Every build takes a sequence
    // number at entry; posting is dropped when a newer
    // build for the same episode already posted. The map
    // is a bounded LRU of tombstones, like fileInfoCache.
    private val notificationSeq = java.util.concurrent.atomic.AtomicLong(0)
    private val latestPostedNotificationSeq =
        object : LinkedHashMap<Int, Long>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<Int, Long>?
            ): Boolean = size > 256
        }

    private var hasCreatedNotChannel = false

    private fun Context.createNotificationChannel() {
        hasCreatedNotChannel = true

        this.createNotificationChannel(
            DOWNLOAD_CHANNEL_ID,
            DOWNLOAD_CHANNEL_NAME,
            DOWNLOAD_CHANNEL_DESCRIPT
        )
    }

    fun cancelAllDownloadNotifications(context: Context) {
        val manager = NotificationManagerCompat.from(context)
        manager.activeNotifications.forEach { notification ->
            if (notification.tag == DOWNLOAD_NOTIFICATION_TAG) {
                manager.cancel(DOWNLOAD_NOTIFICATION_TAG, notification.id)
            }
        }
    }


    /**
     * @param hlsProgress will together with hlsTotal display another notification if used, to lessen the confusion about estimated size.
     * */
    @SuppressLint("StringFormatInvalid")
    private suspend fun createDownloadNotification(
        context: Context,
        source: String?,
        linkName: String?,
        ep: DownloadEpisodeMetadata,
        state: DownloadType,
        progress: Long,
        total: Long,
        notificationCallback: (Int, Notification) -> Unit,
        hlsProgress: Long? = null,
        hlsTotal: Long? = null,
        bytesPerSecond: Long
    ): Notification? {
        val seq = notificationSeq.incrementAndGet()
        try {
            // Audit-28 #6: an unknown total (0) renders as
            // indeterminate progress without a percentage,
            // instead of suppressing the notification or
            // showing a fabricated 100%.

            val builder = NotificationCompat.Builder(context, DOWNLOAD_CHANNEL_ID)
                .setAutoCancel(true)
                .setColorized(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setColor(context.colorFromAttribute(R.attr.colorPrimary))
                .setContentTitle(ep.mainName)
                .setSmallIcon(
                    when (state) {
                        DownloadType.IsDone -> imgDone
                        DownloadType.IsDownloading -> imgDownloading
                        DownloadType.IsPaused -> imgPaused
                        DownloadType.IsFailed -> imgError
                        DownloadType.IsStopped -> imgStopped
                        DownloadType.IsPending -> imgDownloading
                    }
                )

            if (ep.sourceApiName != null) {
                builder.setSubText(ep.sourceApiName)
            }

            if (source != null) {
                val intent = Intent(context, MainActivity::class.java).apply {
                    data = source.toUri()
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                }
                val pendingIntent =
                    PendingIntentCompat.getActivity(context, 0, intent, 0, false)
                builder.setContentIntent(pendingIntent)
            }

            if (state == DownloadType.IsDownloading || state == DownloadType.IsPaused) {
                // Audit-25 #38: progress can pass an estimated
                // total (HLS); Notification progress must stay
                // within [0, max].
                // Audit-26 #18: (total / 1000).toInt() wrapped
                // negative for totals above ~2.1 TB, so the
                // notification showed a full/empty bar. Scale
                // by ratio into a fixed range instead.
                val maxProgress = 1000
                if (total > 0) {
                    builder.setProgress(
                        maxProgress,
                        (progress.toDouble() / total.toDouble() * maxProgress)
                            .toInt().coerceIn(0, maxProgress),
                        false
                    )
                } else if (hlsProgress != null && hlsTotal != null &&
                    hlsTotal > 0
                ) {
                    builder.setProgress(
                        maxProgress,
                        (hlsProgress.toDouble() / hlsTotal.toDouble() *
                            maxProgress).toInt().coerceIn(0, maxProgress),
                        false
                    )
                } else {
                    builder.setProgress(0, 0, true)
                }
            } else if (state == DownloadType.IsPending) {
                builder.setProgress(0, 0, true)
            }

            val rowTwoExtra = if (ep.name != null) " - ${ep.name}\n" else ""
            val rowTwo = if (ep.season != null && ep.episode != null) {
                "${context.getString(R.string.season_short)}${ep.season}:${context.getString(R.string.episode_short)}${ep.episode}" + rowTwoExtra
            } else if (ep.episode != null) {
                "${context.getString(R.string.episode)} ${ep.episode}" + rowTwoExtra
            } else {
                ep.name ?: ""
            }
            val downloadFormat = context.getString(R.string.download_format)

            if (SDK_INT >= Build.VERSION_CODES.O) {
                if (ep.poster != null) {
                    // Audit-26 #22: this notification is re-posted
                    // ~every second and the large icon bitmap is
                    // parceled to SystemUI on every post. At
                    // 512px that was up to ~1 MB of Binder traffic
                    // per second per download; the large icon is
                    // displayed at ~64dp, so 192px is plenty.
                    val poster = withContext(Dispatchers.IO) {
                        context.getImageBitmapFromUrl(ep.poster, maxPx = 192)
                    }
                    if (poster != null)
                        builder.setLargeIcon(poster)
                }

                val progressPercentage: Long
                val progressMbString: String
                val totalMbString: String
                val suffix: String

                val mbFormat = "%.1f MB"

                if (hlsProgress != null && hlsTotal != null && hlsTotal > 0) {
                    // Audit-25 #38: hlsTotal 0 divided by zero
                    // (caught above, notification silently lost)
                    // and estimates could exceed 100%.
                    progressPercentage = (hlsProgress * 100 / hlsTotal).coerceIn(0, 100)
                    progressMbString = hlsProgress.toString()
                    totalMbString = hlsTotal.toString()
                    suffix = " - $mbFormat".format(progress / 1000000f)
                } else {
                    progressPercentage =
                        if (total > 0) (progress * 100 / total).coerceIn(0, 100) else 0
                    progressMbString = mbFormat.format(progress / 1000000f)
                    totalMbString = mbFormat.format(total / 1000000f)
                    suffix = ""
                }

                val mbPerSecondString =
                    if (state == DownloadType.IsDownloading) {
                        " ($mbFormat/s)".format(
                            bytesPerSecond.coerceAtLeast(0).toFloat() / 1000000f
                        )
                    } else ""

                val remainingTime =
                    if (state == DownloadType.IsDownloading) {
                        getEstimatedTimeLeft(context, bytesPerSecond, progress, total)
                    } else ""

                // Audit-28 #6: percentage only with a known
                // total (or HLS segment count); otherwise just
                // the downloaded size and speed.
                val hasKnownProgress = total > 0 ||
                    (hlsProgress != null && hlsTotal != null && hlsTotal > 0)
                val bigText =
                    when (state) {
                        DownloadType.IsDownloading, DownloadType.IsPaused -> {
                            if (hasKnownProgress) {
                                (if (linkName == null) "" else "$linkName\n") + "$rowTwo\n$progressPercentage % ($progressMbString/$totalMbString)$suffix$mbPerSecondString $remainingTime"
                            } else {
                                (if (linkName == null) "" else "$linkName\n") + "$rowTwo\n$progressMbString$mbPerSecondString"
                            }
                        }

                        DownloadType.IsPending -> {
                            (if (linkName == null) "" else "$linkName\n") + rowTwo
                        }

                        DownloadType.IsFailed -> {
                            downloadFormat.format(
                                context.getString(R.string.download_failed),
                                rowTwo
                            )
                        }

                        DownloadType.IsDone -> {
                            downloadFormat.format(context.getString(R.string.download_done), rowTwo)
                        }

                        DownloadType.IsStopped -> {
                            downloadFormat.format(
                                context.getString(R.string.download_canceled),
                                rowTwo
                            )
                        }
                    }

                val bodyStyle = NotificationCompat.BigTextStyle()
                bodyStyle.bigText(bigText)
                builder.setStyle(bodyStyle)
            } else {
                val txt =
                    when (state) {
                        DownloadType.IsDownloading, DownloadType.IsPaused, DownloadType.IsPending -> {
                            rowTwo
                        }

                        DownloadType.IsFailed -> {
                            downloadFormat.format(
                                context.getString(R.string.download_failed),
                                rowTwo
                            )
                        }

                        DownloadType.IsDone -> {
                            downloadFormat.format(context.getString(R.string.download_done), rowTwo)
                        }

                        DownloadType.IsStopped -> {
                            downloadFormat.format(
                                context.getString(R.string.download_canceled),
                                rowTwo
                            )
                        }
                    }

                builder.setContentText(txt)
            }

            if ((state == DownloadType.IsDownloading || state == DownloadType.IsPaused || state == DownloadType.IsPending) && SDK_INT >= Build.VERSION_CODES.O) {
                val actionTypes: MutableList<DownloadActionType> = ArrayList()
                // INIT
                if (state == DownloadType.IsDownloading) {
                    actionTypes.add(DownloadActionType.Pause)
                    actionTypes.add(DownloadActionType.Stop)
                }

                if (state == DownloadType.IsPaused) {
                    actionTypes.add(DownloadActionType.Resume)
                    actionTypes.add(DownloadActionType.Stop)
                }
                if (state == DownloadType.IsPending) {
                    actionTypes.add(DownloadActionType.Stop)
                }

                // ADD ACTIONS
                for (i in actionTypes) {
                    val actionResultIntent = Intent(context, VideoDownloadService::class.java)

                    actionResultIntent.putExtra(
                        "type", when (i) {
                            DownloadActionType.Resume -> "resume"
                            DownloadActionType.Pause -> "pause"
                            DownloadActionType.Stop -> "stop"
                        }
                    )

                    actionResultIntent.putExtra("id", ep.id)
                    // Audit-26 #88: PendingIntent identity ignores
                    // extras, and the arithmetic request code
                    // collided across episodes (id differing by
                    // 1_000_000 with a different action index, or
                    // Int overflow on hash ids) — tapping Pause
                    // on one notification could act on another
                    // episode. A unique data URI per episode+action
                    // makes the identity exact.
                    actionResultIntent.data =
                        "cloudstream-download://${ep.id}/${i.name}".toUri()

                    val pending: PendingIntent = PendingIntent.getService(
                        context, 4337,
                        actionResultIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )

                    builder.addAction(
                        NotificationCompat.Action(
                            when (i) {
                                DownloadActionType.Resume -> pressToResumeIcon
                                DownloadActionType.Pause -> pressToPauseIcon
                                DownloadActionType.Stop -> pressToStopIcon
                            }, when (i) {
                                DownloadActionType.Resume -> context.getString(R.string.resume)
                                DownloadActionType.Pause -> context.getString(R.string.pause)
                                DownloadActionType.Stop -> context.getString(R.string.cancel)
                            }, pending
                        )
                    )
                }
            }

            // Audit-29 B#10: the process-lifetime flag never
            // noticed the user deleting the channel — every
            // later notification posted into a missing channel
            // and vanished. Re-check existence (recreating a
            // deleted channel restores the user's settings).
            if (!hasCreatedNotChannel ||
                (SDK_INT >= Build.VERSION_CODES.O &&
                    (context.getSystemService(Context.NOTIFICATION_SERVICE)
                        as? android.app.NotificationManager)
                        ?.getNotificationChannel(DOWNLOAD_CHANNEL_ID) == null)
            ) {
                context.createNotificationChannel()
            }

            val notification = builder.build()
            // Audit-14 #49: the callback is the single posting
            // path — every caller passes the companion
            // displayNotification, which posts with the same
            // tag/id. This function ALSO posted directly below,
            // so every update cost two Binder calls and the
            // second post overwrote the first.
            // Audit-27: drop stale builds (see notificationSeq).
            // Audit-29 B#10: posting must happen inside the
            // sequence lock — recording the seq then posting
            // outside let a newer build post first and this
            // stale one overwrite it.
            synchronized(latestPostedNotificationSeq) {
                val latest = latestPostedNotificationSeq[ep.id] ?: 0L
                if (seq < latest) return null
                latestPostedNotificationSeq[ep.id] = seq
                notificationCallback(ep.id, notification)
            }
            return notification
        } catch (e: Exception) {
            logError(e)
            return null
        }
    }


    @Throws(IOException::class)
    fun setupStream(
        context: Context,
        name: String,
        folder: String?,
        extension: String,
        tryResume: Boolean,
    ): StreamData {
        return setupStream(
            context.getBasePath().first ?: getDefaultDir(context)
            ?: throw IOException("Bad config"),
            name,
            folder,
            extension,
            tryResume
        )
    }

    /**
     * Sets up the appropriate file and creates a data stream from the file.
     * Used for initializing downloads and backups.
     * */
    @Throws(IOException::class)
    fun setupStream(
        baseFile: SafeFile,
        name: String,
        folder: String?,
        extension: String,
        tryResume: Boolean,
    ): StreamData {
        val displayName = getDisplayName(name, extension)

        val subDir = baseFile.gotoDirectory(folder, createMissingDirectories = true)
            ?: throw IOException("Cant create directory")
        val foundFile = subDir.findFile(displayName)

        // Audit-28 #3: a transient SAF exists()==false (provider
        // hiccup, SD remount) on a resume created a SECOND file
        // beside the partial and restarted from zero, orphaning
        // the partial. Re-check a few times; if the handle is
        // there but existence stays unprovable, fail the attempt
        // (partial + resume package kept) instead of duplicating.
        var foundExists = foundFile?.exists() == true
        if (foundFile != null && !foundExists) {
            repeat(3) {
                if (!foundExists) {
                    Thread.sleep(300)
                    foundExists = foundFile.exists() == true
                }
            }
            if (!foundExists && tryResume) {
                throw IOException("Existing download file not reachable")
            }
        }

        val (file, fileLength) = if (foundFile == null) {
            subDir.createFileOrThrow(displayName) to 0L
        } else if (!foundExists) {
            // Audit-29 B#11: non-resume used to createFileOrThrow
            // beside a handle whose exists() was transiently
            // false — SAF minted "name (1)" and the real file
            // was orphaned. Delete the handle first; if that
            // fails the attempt fails instead of duplicating.
            foundFile.deleteOrThrow()
            subDir.createFileOrThrow(displayName) to 0L
        } else {
            if (tryResume) {
                val length = foundFile.lengthOrThrow()
                // Audit-29 B#11: a negative/unknown length from a
                // flaky provider read as "not resumable" and the
                // partial was truncated. Fail the attempt.
                if (length < 0L) throw IOException("Download file length unknown")
                foundFile to length
            } else {
                foundFile.deleteOrThrow()
                subDir.createFileOrThrow(displayName) to 0L
            }
        }

        return StreamData(fileLength, file)
    }

    /** This class handles the notifications, as well as the relevant key */
    data class DownloadMetaData(
        private val id: Int?,
        private val linkHash : Int,
        // Audit-4 #10: these counters are mutated by the parallel
        // download jobs. @Volatile prevents torn 64-bit reads on
        // 32-bit devices, and every compound mutation (+=, the
        // notify() rate pair) is guarded by counterLock below —
        // previously a lost update could make the final
        // completeness check judge a whole download as failed.
        @Volatile
        var bytesDownloaded: Long = 0,
        @Volatile
        var bytesWritten: Long = 0,

        // Audit-30 B7 (bundel Rendah): written on the
        // download thread, read by notify()/updateFileInfo()
        // on others — @Volatile like the counters above.
        @Volatile
        var totalBytes: Long? = null,

        // notification metadata
        @Volatile
        private var lastUpdatedMs: Long = 0,
        @Volatile
        private var lastDownloadedBytes: Long = 0,
        private val createNotificationCallback: (CreateNotificationMetadata) -> Unit,

        // Audit-13 #6: @Volatile like every neighbouring flag
        // (Audit-4 #10 missed this one) — the pause-wait loops
        // read ONLY this flag, written from the service thread
        // via the event listener with no lock, so without a
        // happens-before edge a Resume could formally never be
        // seen and the download would sit "paused" forever.
        @Volatile
        private var internalType: DownloadType = DownloadType.IsPending,
        val isHLS : Boolean,
        // how many segments that we have downloaded
        @Volatile
        var hlsProgress: Int = 0,
        // how many segments that exist
        @Volatile
        var hlsTotal: Int? = null,
        // this is how many segments that has been written to the file
        // will always be <= hlsProgress as we may keep some in a buffer
        @Volatile
        var hlsWrittenProgress: Int = 0,

        // this is used for copy with metadata on how much we have downloaded for setKey
        @Volatile
        private var downloadFileInfoTemplate: DownloadedFileInfo? = null
    ) : Closeable {
        // Audit-4 #1: the HLS resume checkpoint pairs the written
        // segment count with the exact file length at that count.
        // The pair is only ever replaced as a whole (from inside the
        // download write lock, or when a download starts), so a
        // persisted pair always describes a real prefix of the file.
        // The old count-only extraInfo could not detect the extra
        // segments an abrupt kill leaves in the file tail, and resume
        // appended duplicates of them.
        @Volatile
        private var hlsCheckpoint: Pair<Int, Long> = Pair(0, 0L)

        // Audit-5 #9: fingerprint of the playlist the checkpoint
        // belongs to (segment URL paths + durations), persisted as
        // the third extraInfo component. The (count, bytes) pair
        // alone cannot tell that the content behind a stable m3u8
        // URL changed between sessions.
        @Volatile
        var hlsPlaylistFingerprint: String? = null

        // Audit-25 #3: set only when the download verified
        // complete (all HLS segments written / full plain
        // byte count); persisted as DownloadedFileInfo.isComplete
        // so an HLS size estimate is never read as completion.
        @Volatile
        var downloadCompleted: Boolean = false

        // Audit-4 #37: segment index of the checkpoint as of the
        // last updateFileInfo() persist (any path). notify() uses
        // it to avoid re-persisting every second.
        @Volatile
        private var lastPersistedHlsIndex: Int = 0

        fun setHlsCheckpoint(index: Int, bytes: Long) {
            hlsCheckpoint = Pair(index, bytes)
        }

        // Audit-4 #10: guards every compound counter mutation.
        private val counterLock = Any()

        fun setResumeLength(length: Long) {
            synchronized(counterLock) {
                bytesDownloaded = length
                bytesWritten = length
                lastDownloadedBytes = length
            }
        }

        /** Returns the appropriate failed status based on download progress */
        fun failedStatus() = if (this.bytesWritten > DOWNLOAD_PARTIAL_MIN_SIZE)
            DOWNLOAD_PARTIAL_SUCCESS
        else
            DOWNLOAD_FAILED

        val approxTotalBytes: Long
            // Fork fix (audit #18): hlsProgress is 0 before the first
            // segment; dividing by it produced NaN/Infinity estimates.
            // Audit-28 #6: an unknown total is 0, not
            // bytesDownloaded — the old fallback displayed 100%
            // for the whole download and persisted total ==
            // downloaded, which read back as a complete file.
            // An HLS estimate at/below the downloaded bytes is
            // likewise unknown (segment progress still shows).
            get() = totalBytes ?: hlsTotal?.let { total ->
                if (hlsProgress <= 0 || total <= 0) {
                    0L
                } else {
                    (bytesDownloaded * (total / hlsProgress.toFloat()))
                        .toLong()
                        .takeIf { it > bytesDownloaded } ?: 0L
                }
            } ?: 0L

        @Volatile
        private var stopListener: (() -> Unit)? = null

        /** on cancel button pressed or failed invoke this once and only once */
        fun setOnStop(callback: (() -> Unit)) {
            stopListener = callback
        }

        fun removeStopListener() {
            stopListener = null
        }

        private val downloadEventListener = { event: Pair<Int, DownloadActionType> ->
            if (event.first == id) {
                when (event.second) {
                    DownloadActionType.Pause -> {
                        type = DownloadType.IsPaused
                    }

                    DownloadActionType.Stop -> {
                        type = DownloadType.IsStopped
                        // Audit-26 #4: clear before invoking —
                        // the callback cancels jobs, which can
                        // re-enter this listener; invoking first
                        // fired it twice (and a throw left it
                        // armed for the next Stop).
                        val listener = stopListener
                        stopListener = null
                        listener?.invoke()
                    }

                    DownloadActionType.Resume -> {
                        type = DownloadType.IsDownloading
                    }
                }
            }
        }

        private fun updateFileInfo() {
            if (id == null) return
            // Audit-25 #16: a stopped download's file is deleted
            // by the download loop, so persisting its info here
            // only resurrects the KEY_DOWNLOAD_INFO entry that
            // deleteFile just removed (close() runs after the
            // delete). Pause/failure still persist for resume.
            if (internalType == DownloadType.IsStopped) return
            downloadFileInfoTemplate?.let { template ->
                /** This looks strange, but fixes an issue where we do an instant retry, and it fails immediately,
                 * eg. by turning off wifi */
                // Audit-28 #6: never persist total == downloaded
                // for an unfinished download — that reads back
                // as complete/100%. Unknown stays 0; a previous
                // exact total for the same link is kept only
                // while it is still ahead of the downloaded
                // bytes; a verified-complete download persists
                // its written size.
                val totalBytesValue = when {
                    downloadCompleted ->
                        maxOf(totalBytes ?: 0L, bytesWritten)
                    approxTotalBytes > bytesDownloaded ->
                        approxTotalBytes
                    else -> {
                        val prevInfo = getKey<DownloadedFileInfo>(
                            KEY_DOWNLOAD_INFO,
                            id.toString()
                        )
                        if (prevInfo != null &&
                            prevInfo.linkHash == linkHash &&
                            prevInfo.totalBytes > bytesDownloaded
                        ) {
                            prevInfo.totalBytes
                        } else {
                            totalBytes?.takeIf { it > bytesDownloaded }
                                ?: 0L
                        }
                    }
                }

                setKey(
                    KEY_DOWNLOAD_INFO,
                    id.toString(),
                    template.copy(
                        linkHash = linkHash,
                        totalBytes = totalBytesValue,
                        isComplete = downloadCompleted,
                        extraInfo = if (isHLS) {
                            // Audit-4 #1: persist the (segment count,
                            // file byte length) checkpoint pair.
                            // Audit-5 #9: plus the playlist
                            // fingerprint as a third component.
                            val checkpoint = hlsCheckpoint
                            val base = "${checkpoint.first}:${checkpoint.second}"
                            val fingerprint = hlsPlaylistFingerprint
                            if (fingerprint != null) "$base:$fingerprint" else base
                        } else template.extraInfo
                        // Audit-14 #1: the plain-file branch used
                        // to write null here, discarding the
                        // "v1:" content validator the template
                        // carries (Audit-7 #3) — the stored
                        // validator was therefore always null and
                        // the resume check never fired.
                    )
                )
                // Audit-4 #37: every persist path funnels through
                // here, so this keeps the notify() gate accurate.
                if (isHLS) {
                    lastPersistedHlsIndex = hlsCheckpoint.first
                }
            }
        }

        fun setDownloadFileInfoTemplate(template: DownloadedFileInfo) {
            downloadFileInfoTemplate = template
            updateFileInfo()
        }

        init {
            if (id != null) {
                downloadEvent += downloadEventListener
            }
        }

        override fun close() {
            // Audit-29 B#13: plain downloads with a known total
            // never persisted on close, so isComplete=true (and
            // the final validator/total) only survived via the
            // byte-count inference. Persist unconditionally;
            // updateFileInfo already refuses IsStopped.
            updateFileInfo()
            if (id != null) {
                downloadEvent -= downloadEventListener
                // Audit-28 #4: a paused download is not terminal;
                // dropping its status made the button fall back
                // to a byte-count guess during the pause gap.
                if (internalType != DownloadType.IsPaused) {
                    downloadStatus -= id
                }
                // Audit-13 #18: evict the file-info cache too —
                // an entry cached just before this download ran
                // (partial size) became cacheable again the
                // moment downloadStatus dropped the id, and was
                // served as current for the rest of its TTL.
                fileInfoCache.remove(id)
            }
            stopListener = null
        }

        private val typeLock = Any()

        var type
            get() = internalType
            set(value) {
                // Audit-27: first terminal state wins. The
                // check-then-act at call sites let a late
                // IsStopped/IsFailed/IsDownloading overwrite
                // Done (or Failed overwrite Stopped) when the
                // file checker, a job failure and the finish
                // path raced.
                // Audit-29 B#12: the guard itself was
                // check-then-act — Done and Failed racing could
                // both read a non-terminal current and both
                // write, last writer winning. Transition under
                // a lock; notify outside it.
                val accepted = synchronized(typeLock) {
                    val current = internalType
                    if (current != value &&
                        (current == DownloadType.IsDone ||
                            current == DownloadType.IsFailed ||
                            current == DownloadType.IsStopped)
                    ) {
                        false
                    } else {
                        // Audit-25 #3: IsDone is only assigned after
                        // the completeness checks pass.
                        if (value == DownloadType.IsDone) downloadCompleted = true
                        internalType = value
                        true
                    }
                }
                if (accepted) notify()
            }

        fun onDelete() {
            bytesDownloaded = 0
            // Audit-30 B7 (bundel Rendah): the rate pair kept
            // the pre-delete byte count, so notify() below
            // reported a negative bytes/sec.
            synchronized(counterLock) {
                lastDownloadedBytes = 0
                lastUpdatedMs = System.currentTimeMillis()
            }
            // Audit-29 B#13: bytesWritten/checkpoint survived
            // delete, so a later close() persisted the deleted
            // file's checkpoint as if it still existed.
            bytesWritten = 0
            hlsCheckpoint = Pair(0, 0L)
            downloadCompleted = false
            hlsWrittenProgress = 0
            hlsProgress = 0
            if (id != null)
                downloadDeleteEvent(id)

            notify()
        }

        companion object {
            const val UPDATE_RATE_MS: Long = 1000L
        }

        @JvmName("DownloadMetaDataNotify")
        private fun notify() {
            // Audit-4 #10: snapshot the rate pair and the progress
            // values under counterLock (this answers the old
            // "TODO MUTEX?" below). The callbacks run outside the
            // lock so a listener can never deadlock against a
            // counter update.
            val snapshot = synchronized(counterLock) {
                // max 10 sec between notifications, min 0.1s, this is to stop div by zero
                val dt = (System.currentTimeMillis() - lastUpdatedMs).coerceIn(100, 10000)

                val bytesPerSecond =
                    ((bytesDownloaded - lastDownloadedBytes) * 1000L) / dt

                lastDownloadedBytes = bytesDownloaded
                lastUpdatedMs = System.currentTimeMillis()

                NotifySnapshot(
                    bytesPerSecond = bytesPerSecond,
                    bytesDownloaded = bytesDownloaded,
                    approxTotalBytes = approxTotalBytes,
                    hlsProgress = hlsProgress,
                    type = internalType
                )
            }
            try {
                val bytes = snapshot.approxTotalBytes

                // notification creation
                if (isHLS) {
                    createNotificationCallback(
                        CreateNotificationMetadata(
                            snapshot.type,
                            snapshot.bytesDownloaded,
                            bytes,
                            hlsTotal = hlsTotal?.toLong(),
                            hlsProgress = snapshot.hlsProgress.toLong(),
                            bytesPerSecond = snapshot.bytesPerSecond
                        )
                    )
                } else {
                    createNotificationCallback(
                        CreateNotificationMetadata(
                            snapshot.type,
                            snapshot.bytesDownloaded,
                            bytes,
                            bytesPerSecond = snapshot.bytesPerSecond
                        )
                    )
                }

                // as hls has an approx file size we want to update this metadata
                if (isHLS) {
                    // Audit-4 #37: notify() runs ~1x/sec, and
                    // persisting here unconditionally rewrote the
                    // whole preferences file every second for the
                    // entire download, defeating the Audit-3 #6
                    // every-10-segments batching in
                    // setWrittenSegment. Persist from here only
                    // when the checkpoint advanced >= 10 segments
                    // since the last persist (from any path) or on
                    // a terminal state; close() and the type setter
                    // still persist unconditionally, so the
                    // Audit-4 #1 resume guarantee is unchanged.
                    val advanced = hlsCheckpoint.first - lastPersistedHlsIndex
                    if (advanced >= 10 ||
                        snapshot.type == DownloadType.IsStopped ||
                        snapshot.type == DownloadType.IsFailed ||
                        snapshot.type == DownloadType.IsDone
                    ) {
                        updateFileInfo()
                    }
                }

                if (snapshot.type == DownloadType.IsStopped || snapshot.type == DownloadType.IsFailed) {
                    val listener = stopListener
                    stopListener = null
                    listener?.invoke()
                }

                // push all events, this *should* not crash
                if (id != null) {
                    downloadStatus[id] = type
                    downloadProgressEvent(Triple(id, snapshot.bytesDownloaded, bytes))
                    downloadStatusEvent(id to type)
                }
            } catch (t: Throwable) {
                // Audit-4 #42: this used to rethrow on DEBUG
                // builds, crashing the download loop mid-download
                // for any notification-path failure — the exact
                // thing the "should not crash" comment above says
                // must not happen. Log only, on every build type.
                logError(t)
            }
        }

        // Audit-4 #10: one consistent set of progress values for a
        // single notify() pass, captured under counterLock.
        private data class NotifySnapshot(
            val bytesPerSecond: Long,
            val bytesDownloaded: Long,
            val approxTotalBytes: Long,
            val hlsProgress: Int,
            val type: DownloadType
        )

        private fun checkNotification() {
            // Audit-14 #50: the gate used to read lastUpdatedMs
            // OUTSIDE counterLock while notify() stamped it
            // inside, so parallel addBytes callers all passed
            // the gate before any of them stamped. Run the
            // check and the notify under the same lock
            // (notify's own synchronized block is reentrant);
            // the stamp stays inside notify(), where the
            // bytes/sec dt is computed from it.
            synchronized(counterLock) {
                if (lastUpdatedMs + UPDATE_RATE_MS > System.currentTimeMillis()) return
                notify()
            }
        }


        /** adds the length and pushes a notification if necessary */
        fun addBytes(length: Long) {
            // Audit-4 #10: += on a plain var lost updates when the
            // parallel download jobs raced.
            synchronized(counterLock) {
                bytesDownloaded += length
            }
            // we don't want to update the notification after it is paused,
            // download progress may not stop directly when we "pause" it
            if (type == DownloadType.IsDownloading) checkNotification()
        }

        fun addBytesWritten(length: Long) {
            synchronized(counterLock) {
                bytesWritten += length
            }
        }

        /** adds the length + hsl progress and pushes a notification if necessary */
        fun addSegment(length: Long) {
            // Audit-4 #10: both counters move as one locked step.
            synchronized(counterLock) {
                hlsProgress += 1
                bytesDownloaded += length
            }
            if (type == DownloadType.IsDownloading) checkNotification()
        }

        fun setWrittenSegment(segmentIndex: Int) {
            // Audit-4 #10: the progress + checkpoint update is one
            // locked step; the prefs write itself stays outside.
            val shouldPersist = synchronized(counterLock) {
                hlsWrittenProgress = segmentIndex + 1
                // Audit-4 #1: bytesWritten was already updated by
                // addBytesWritten just before this call (both write paths),
                // so this pair always describes the file's current prefix.
                hlsCheckpoint = Pair(hlsWrittenProgress, bytesWritten)
                hlsWrittenProgress % 10 == 0
            }
            // Audit-3 #6: persisting rewrites the whole prefs file,
            // so doing it for every segment made HLS downloads write
            // the same XML hundreds of times. Every 10 segments is
            // enough: close() and every state transition still call
            // updateFileInfo(), so an abrupt kill loses at most the
            // last few segments of resume progress — and since
            // Audit-4 #1 the resume side verifies the file length
            // against the persisted checkpoint before appending, so
            // the segments past it can no longer be duplicated.
            if (shouldPersist) {
                updateFileInfo()
            }
        }
    }


    // Audit-28 #4: pause abort. Thrown out of the read loop /
    // write callback so resolve() closes the response stream
    // (releasing the socket) instead of holding the connection
    // open behind backpressure for the whole pause.
    private class PausedDownloadException : Exception()

    // Audit-23 #14: mid-chunk network failure with progress.
    private class ChunkReadException(
        val reachedByte: Long,
        cause: Throwable
    ) : Exception(cause)

    // Audit-26 #16: HTTP 429/503 is the server asking us to
    // slow down, not a permanent failure — but resolve() threw
    // IllegalStateException for every non-2xx and resolveSafe
    // maps that to "no retries", so one rate-limit answer
    // failed the whole download. Carry the status (and any
    // Retry-After) so the retry loop can back off instead.
    private class RetryableHttpException(
        val code: Int,
        val retryAfterMs: Long?,
    ) : Exception("HTTP $code")

    data class LazyStreamDownloadData(
        private val url: String,
        private val headers: Map<String, String>,
        private val referer: String,
        /** This specifies where chunk i starts and ends,
         * bytes=${chuckStartByte[ i ]}-${chuckStartByte[ i+1 ] -1}
         * where out of bounds => bytes=${chuckStartByte[ i ]}- */
        private val chuckStartByte: LongArray,
        val totalLength: Long?,
        val downloadLength: Long?,
        val chuckSize: Long,
        val bufferSize: Int,
        val isResumed: Boolean,
        // Audit-7 #3: content validator (ETag, falling back to
        // Last-Modified) seen by the probe, so a resume can tell
        // whether the remote file is still the same content the
        // partial bytes came from.
        val contentValidator: String? = null,
        // Audit-26 #30: declared media type from HEAD/probe,
        // for rejecting error pages served as the file.
        val contentType: String? = null,
    ) {
        val size get() = chuckStartByte.size

        // Audit-28 #4: response streams currently being read, so
        // a pause can close them from the watcher and unblock a
        // stalled read instead of holding the socket until the
        // server times out.
        private val activeStreams =
            java.util.Collections.newSetFromMap(
                java.util.concurrent.ConcurrentHashMap<java.io.InputStream, Boolean>()
            )

        fun closeActiveStreams() {
            activeStreams.forEach { stream ->
                try {
                    stream.close()
                } catch (_: Throwable) {
                }
            }
        }

        /** returns what byte it has downloaded,
         * so start at 10 and download 4 bytes = return 14
         *
         * the range is [startByte, endByte) to be able to do [a, b) [b, c) ect
         *
         * [a, null) will return inclusive to eof = [a, eof]
         *
         * throws an error if initial get request fails, can be specified as return startByte
         * */
        @Throws
        private suspend fun resolve(
            startByte: Long,
            endByte: Long?,
            buffer: ByteArray,
            isPaused: () -> Boolean,
            callback: (suspend CoroutineScope.(LazyStreamDownloadResponse) -> Unit)
        ): Long = withContext(Dispatchers.IO) {
            var currentByte: Long = startByte
            val stopAt = endByte ?: Long.MAX_VALUE
            if (currentByte >= stopAt) return@withContext currentByte
            // Audit-28 #4: never open a socket while paused.
            if (isPaused()) throw PausedDownloadException()

            val request = app.get(
                url,
                headers = headers + mapOf(
                    // range header is inclusive so [startByte, endByte-1] = [startByte, endByte)
                    // if nothing at end the server will continue until eof
                    "Range" to "bytes=$startByte-" // ${endByte?.minus(1)?.toString() ?: "" }
                ),
                referer = referer,
            )
            // Audit-6 #3: the body was trusted to start at
            // startByte without ever looking at the status code
            // (only the one-time probe in streamLazy checks for
            // 206). A parallel chunk answered 200 — a CDN node
            // ignoring Range — had the start of the file written
            // at this chunk's offset; the total length still
            // matched, so the final size check declared the
            // corrupt file done. An error status would likewise
            // write the error page into the file. Fail the chunk
            // instead (IllegalStateException = no retries in
            // resolveSafe, partial file kept for resume).
            // Audit-23 #56: a 206 whose Content-Range starts
            // elsewhere (stale CDN node, wrong mirror) wrote
            // misaligned bytes at this chunk's offset.
            val rangeStart = request.headers["Content-Range"]
                ?.trim()?.lowercase()
                ?.removePrefix("bytes")?.trim()
                ?.substringBefore('-')?.trim()?.toLongOrNull()
            // Audit-25 #17: resuming a file that is already
            // complete asks for Range: bytes=<total>- and the
            // server answers 416 with Content-Range: bytes
            // */<total>. That is proof of completion, not a
            // failure — small complete files (single range)
            // used to fail every resume this way, while large
            // ones built an empty chunk table and succeeded.
            if (request.code == 416 && startByte > 0) {
                val rangeTotal = request.headers["Content-Range"]
                    ?.substringAfter('/', "")?.trim()?.toLongOrNull()
                request.body.close()
                if (rangeTotal == startByte) {
                    return@withContext startByte
                }
                throw IllegalStateException(
                    "Chunk at byte $startByte answered with HTTP 416" +
                        " (Content-Range total $rangeTotal)"
                )
            }
            if (request.code == 429 || request.code == 503) {
                val code = request.code
                // Retry-After in delta-seconds form; the
                // HTTP-date form is ignored (exponential
                // backoff covers it). Cap the wait so a hostile
                // or broken server cannot park the job forever.
                val retryAfterMs = request.headers["Retry-After"]
                    ?.trim()?.toLongOrNull()
                    ?.coerceIn(0, 60)?.times(1000)
                request.body.close()
                throw RetryableHttpException(code, retryAfterMs)
            }
            if (request.code !in 200..299 ||
                (startByte > 0 && request.code != 206) ||
                (startByte > 0 && rangeStart != startByte) ||
                (request.code == 206 && rangeStart != null && rangeStart != startByte)
            ) {
                val code = request.code
                request.body.close()
                throw IllegalStateException(
                    "Chunk at byte $startByte answered with HTTP $code" +
                        " (Content-Range start $rangeStart)"
                )
            }
            // Audit-28 #4: pause landed while connecting.
            if (isPaused()) {
                request.body.close()
                throw PausedDownloadException()
            }
            val requestStream = request.body.byteStream()
            activeStreams.add(requestStream)

            // Audit-29 #B6: what this response declared it
            // would send. The probe may know no total
            // (chunked HEAD), and resolveSafe treats the
            // open-ended last chunk as done wherever it
            // ends — a body cut short against its own
            // Content-Length / Content-Range total (clean
            // FIN, close-delimited) was marked IsDone
            // truncated. EOF before the declared length is
            // a chunk read failure and retries from the
            // reached byte like a dropped connection.
            val declaredLength = request.headers["Content-Length"]
                ?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
            val declaredTotal = request.headers["Content-Range"]
                ?.substringAfter('/', "")?.trim()?.toLongOrNull()
            var reachedEof = false

            var read: Int = -1
            var writeFailure: Throwable? = null

            try {
                while (requestStream.read(buffer, 0, bufferSize).also { read = it } >= 0) {
                    // Audit-23 #13: stop must stop the network
                    // too. The callback returned early once
                    // cancelled, but this loop never checked, so
                    // the chunk (or, with no known total, the
                    // whole file) kept downloading and being
                    // discarded — quota burned, jobs.join() held,
                    // the download ID not released.
                    if (!isActive) throw CancellationException()
                    // Audit-28 #4: pause aborts the read; the
                    // finally below closes the stream/socket.
                    // Bytes already delivered stay written or
                    // pending-dropped — resume re-requests from
                    // the written prefix, so nothing duplicates.
                    if (isPaused()) throw PausedDownloadException()
                    val start = currentByte
                    currentByte += read.toLong()

                    // this stops overflow
                    val response = if (currentByte >= stopAt) {
                        LazyStreamDownloadResponse(buffer, start, stopAt)
                    } else {
                        LazyStreamDownloadResponse(buffer, start, currentByte)
                    }
                    try {
                        callback(response)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: PausedDownloadException) {
                        throw e
                    } catch (t: Throwable) {
                        // Audit-5 #1: the callback writes to the
                        // file (and drains the pending queue). A
                        // failure there — disk full, SAF provider
                        // error — is NOT a network EOF, but the
                        // catch-all below used to swallow it as
                        // one: currentByte had already advanced
                        // past the unwritten bytes, so resolveSafe
                        // reported the chunk done, later data piled
                        // into pendingData behind the permanent
                        // gap, and the download either hung on the
                        // 16 MB throttle forever or was declared
                        // IsDone over a corrupt file (the final
                        // check compares bytesDownloaded, which the
                        // callback increments before writing, never
                        // bytesWritten). Fail the chunk instead:
                        // resolveSafe maps IllegalStateException to
                        // a failed chunk with no retries, and the
                        // partial file is kept for resume.
                        writeFailure = t
                        break
                    }
                    if (currentByte >= stopAt) break
                }
                // The loop only exits without break on EOF
                // (read < 0) or via the writeFailure break,
                // which is thrown below either way.
                reachedEof = read < 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: PausedDownloadException) {
                throw e
            } catch (t: Throwable) {
                // Audit-28 #4: the pause watcher closed this
                // stream to unblock the read — that is a pause,
                // not a chunk failure to retry.
                if (isPaused()) throw PausedDownloadException()
                // Audit-23 #14: a read failure is not EOF.
                if (currentByte < stopAt) {
                    throw ChunkReadException(currentByte, t)
                }
                logError(t)
            } finally {
                activeStreams.remove(requestStream)
                requestStream.closeQuietly()
            }

            writeFailure?.let {
                throw IllegalStateException("Download write callback failed", it)
            }

            // Audit-29 #B6: see declaredLength above. Only
            // the open-ended chunk can end at EOF short of
            // the declaration; bounded chunks already fail
            // in resolveSafe when start < end.
            if (reachedEof && endByte == null &&
                ((declaredLength != null &&
                    currentByte - startByte < declaredLength) ||
                    (declaredTotal != null &&
                        currentByte < declaredTotal))
            ) {
                throw ChunkReadException(
                    currentByte,
                    IOException(
                        "Truncated body at $currentByte " +
                            "(declared length $declaredLength, " +
                            "total $declaredTotal)"
                    )
                )
            }

            return@withContext currentByte
        }

        /** retries the resolve n times and returns true if successful */
        suspend fun resolveSafe(
            index: Int,
            retries: Int = 3,
            buffer: ByteArray,
            isPaused: () -> Boolean,
            callback: (suspend CoroutineScope.(LazyStreamDownloadResponse) -> Unit)
        ): Boolean {
            var start = chuckStartByte.getOrNull(index) ?: return false
            val end = chuckStartByte.getOrNull(index + 1)

            // Audit-26 #16: rate-limit answers get their own
            // retry budget on top of the generic one — three
            // quick attempts are exactly what a 429 is telling
            // us not to do.
            var rateLimitRetries = 0
            var i = 0
            while (i < retries) {
                try {
                    // in case
                    start = resolve(start, end, buffer, isPaused, callback)
                    // no end defined, so we don't care exactly where it ended
                    if (end == null) return true
                    // we have download more or exactly what we needed
                    if (start >= end) return true
                    i++
                } catch (e: PausedDownloadException) {
                    // Audit-28 #4: pause is not a retryable failure.
                    throw e
                } catch (e: RetryableHttpException) {
                    if (isPaused()) throw PausedDownloadException()
                    if (++rateLimitRetries > 5) return false
                    val backoffMs = e.retryAfterMs
                        ?: (1000L shl (rateLimitRetries - 1)).coerceAtMost(30_000L)
                    delay(backoffMs)
                } catch (_: IllegalStateException) {
                    return false
                } catch (e: CancellationException) {
                    // Audit-29 B#14: cancellation is the caller's
                    // stop signal, not a chunk failure — returning
                    // false let the mirror loop treat a stop as a
                    // failed chunk and keep working.
                    throw e
                } catch (e: ChunkReadException) {
                    if (isPaused()) throw PausedDownloadException()
                    // Audit-23 #14: resume the retry from where
                    // the connection dropped, not the chunk
                    // start (re-delivered bytes would double
                    // count and strand in pendingData).
                    if (e.reachedByte > start) start = e.reachedByte
                    i++
                } catch (_: Throwable) {
                    if (isPaused()) throw PausedDownloadException()
                    i++
                }
            }
            return false
        }
    }

    // Audit-26 #19: GET range probe used when HEAD failed or
    // did not declare Accept-Ranges. The probe status is
    // validated too — a 403/404 here means the mirror is dead,
    // and trusting its Content-Length wrote the error page as
    // the download. Reports the total length (Content-Range
    // total, or the full body size on a 200) and the content
    // validator through [onProbe]; returns range support.
    @Throws
    private suspend fun probeRangeSupport(
        url: String,
        headers: Map<String, String>,
        referer: String,
        knownLength: Long?,
        onProbe: (length: Long?, validator: String?, contentType: String?) -> Unit,
    ): Boolean {
        val getRequest = app.get(
            url,
            headers = headers + mapOf(
                "Range" to "bytes=0-${
                    knownLength?.let { max ->
                        minOf(maxOf(max - 1L, 3L), 1023L)
                    } ?: 1023L
                }"
            ),
            referer = referer,
        )
        try {
            if (getRequest.code !in 200..299) {
                throw IOException(
                    "Download probe answered HTTP ${getRequest.code}"
                )
            }
            // https://developer.mozilla.org/en-US/docs/Web/HTTP/Headers/Content-Range
            val rangeTotal = getRequest.headers["Content-Range"]
                ?.trim()?.lowercase()?.let { range ->
                    if (range.startsWith("bytes")) {
                        // may be '*' if unknown
                        range.substringAfter("/").trim().toLongOrNull()
                    } else {
                        Log.v(TAG, "Unknown Content-Range unit: $range")
                        null
                    }
                }
            val length = rangeTotal
                ?: if (getRequest.code == 200) {
                    getRequest.size?.takeIf { it > 0 }
                } else knownLength
            onProbe(
                length,
                getRequest.headers["ETag"]
                    ?: getRequest.headers["Last-Modified"],
                getRequest.headers["Content-Type"]
            )
            // supports range if status is partial content
            // https://developer.mozilla.org/en-US/docs/Web/HTTP/Status/206
            // Audit-29 B#15: a 206 whose Content-Range does not
            // start at 0 did not answer our range — trusting it
            // enabled parallel chunks against a server/mirror
            // serving a different slice.
            if (getRequest.code == 206) {
                val rangeStart = getRequest.headers["Content-Range"]
                    ?.trim()?.lowercase()
                    ?.removePrefix("bytes")?.trim()
                    ?.substringBefore('-')?.trim()?.toLongOrNull()
                return rangeStart == 0L
            }
            return false
        } finally {
            // Audit-3 #30: never leave the probe body unclosed.
            getRequest.body.close()
        }
    }

    @Throws
    suspend fun streamLazy(
        url: String,
        headers: Map<String, String>,
        referer: String,
        startByte: Long,
        /** how many bytes every connection should be, by default it is 10 MiB */
        chuckSize: Long = (1 shl 20) * 10,
        /** maximum bytes in the buffer that responds */
        bufferSize: Int = DEFAULT_BUFFER_SIZE,
        /** how many bytes bytes it should require to use the parallel downloader instead,
         * if we download a very small file we don't want it parallel */
        maximumSmallSize: Long = chuckSize * 2
    ): LazyStreamDownloadData {
        // we don't want to make a separate connection for every 1kb
        require(chuckSize > 1000)

        val headRequest = app.head(url = url, headers = headers, referer = referer)
        // Audit-26 #19: the HEAD status was never checked. A
        // 403/404/405 error page's Content-Length, Accept-Ranges
        // and ETag were trusted as the file's — the download
        // then "resumed" against a bogus total/validator or
        // wrote the error page. Many hosts also reject HEAD
        // while serving GET fine, so a failed HEAD falls back
        // to the GET range probe below instead of failing.
        val headOk = headRequest.code in 200..299
        // Audit-30 B1: the HEAD body was never closed, so
        // every download attempt (and every mirror retry)
        // held its connection out of the pool until GC.
        // Snapshot the headers we need, then close at once.
        val headAcceptRanges = headRequest.headers["Accept-Ranges"]
        val headValidator = headRequest.headers["ETag"]
            ?: headRequest.headers["Last-Modified"]
        val headContentType = headRequest.headers["Content-Type"]
        var contentLength = if (headOk) headRequest.size else null
        runCatching { headRequest.body.close() }
        if (contentLength != null && contentLength <= 0) contentLength = null
        var probeValidator: String? = null
        var probeContentType: String? = null

        val hasRangeSupport = when {
            !headOk -> probeRangeSupport(url, headers, referer, contentLength) { length, validator, contentType ->
                contentLength = length
                probeValidator = validator
                probeContentType = contentType
            }
            // server has stated it has no support
            headAcceptRanges?.lowercase()?.trim() == "none" -> false
            // server has stated it has support
            headAcceptRanges?.lowercase()?.trim() == "bytes" -> true
            // if null or undefined (as bytes is the only range unit formally defined)
            // If the get request returns partial content we support range
            else -> {
                headAcceptRanges?.let { range ->
                    Log.v(TAG, "Unknown Accept-Ranges tag: $range")
                }
                probeRangeSupport(url, headers, referer, contentLength) { length, validator, contentType ->
                    if (contentLength == null) contentLength = length
                    probeValidator = validator
                    probeContentType = contentType
                }
            }
        }

        // Audit-26 #26: signed download URLs carry tokens in
        // the query (and sometimes the path); log the host
        // only, never the full URL.
        Log.d(
            TAG,
            "Starting stream with host=${url.toUri().host}, startByte=$startByte, contentLength=$contentLength, hasRangeSupport=$hasRangeSupport"
        )

        var downloadLength: Long? = null

        // Audit-26 #5: a partial file LONGER than the remote
        // total (content replaced/shrunk since the partial was
        // written) made downloadLength negative and the chunk
        // table size negative too — NegativeArraySizeException
        // crashed the download before downloadThing's
        // startAt > totalLength restart check could run. Clamp
        // to zero here; the caller still sees totalLength <
        // startAt and restarts the file from scratch, and
        // startAt == totalLength stays the empty-table success.
        val remainingLength = contentLength?.let {
            (it - startByte.coerceAtLeast(0)).coerceAtLeast(0)
        }

        val ranges = if (!hasRangeSupport) {
            // is the equivalent of [0..EOF] as we cant resume, nor can parallelize it
            downloadLength = contentLength
            LongArray(1) { 0 }
        } else if (contentLength == null || (contentLength ?: 0) < maximumSmallSize) {
            downloadLength = remainingLength
            // is the equivalent of [startByte..EOF] as we don't know the size we can only do one
            // connection
            LongArray(1) { startByte }
        } else {
            downloadLength = remainingLength
            // div with ceiling as
            // this makes the last part "unknown ending" and it will break at EOF
            // so eg startByte = 0, downloadLength = 13, chuckSize = 10
            // = LongArray(2) { 0, 10 } = [0,10) + [10..EOF]
            val remaining = remainingLength ?: 0
            // Audit-26 #18: a huge declared total (broken or
            // hostile Content-Length near Long.MAX_VALUE)
            // overflowed (remaining + chuckSize - 1), wrapped
            // the chunk count negative/huge, and tried to
            // allocate that LongArray. Cap the table size by
            // growing the effective chunk instead, and count
            // with (remaining - 1) / size + 1, which cannot
            // overflow for remaining > 0.
            val maxChunks = 200_000L
            val effectiveChuckSize =
                if (remaining / chuckSize > maxChunks) {
                    remaining / maxChunks + 1
                } else {
                    chuckSize
                }
            val chunkCount = if (remaining <= 0) 0
            else ((remaining - 1) / effectiveChuckSize + 1).toInt()
            LongArray(chunkCount) { idx ->
                startByte + idx * effectiveChuckSize
            }
        }

        return LazyStreamDownloadData(
            url = url,
            headers = headers,
            referer = referer,
            chuckStartByte = ranges,
            downloadLength = downloadLength,
            totalLength = contentLength,
            chuckSize = chuckSize,
            bufferSize = bufferSize,
            // we have only resumed if we had a downloaded file and we can resume
            isResumed = startByte > 0 && hasRangeSupport,
            // Audit-7 #3: ETag is the strong validator; fall back
            // to Last-Modified when the server sends no ETag.
            // Audit-29 B#30: when HEAD succeeded but carried no
            // validator, the GET probe's validator was discarded
            // and the resume content check never fired. The
            // probe is the actual ranged response — prefer it.
            contentValidator = probeValidator ?: if (headOk) {
                headValidator
            } else null,
            contentType = if (headOk) {
                headContentType ?: probeContentType
            } else probeContentType
        )
    }


    /** download a file that consist of a single stream of data*/
    // Audit-14 #51: the external-deletion watcher existed as
    // two identical copies (plain-file and HLS downloads) —
    // one shared implementation now; fixes apply to both.
    private fun CoroutineScope.launchFileChecker(
        exists: () -> Boolean,
        fileMutex: Mutex,
        metadata: DownloadMetaData,
    ) = launch(Dispatchers.IO) {
        // Audit-28 #3: one transient exists()==false (SAF
        // provider hiccup, SD remount) marked the download
        // IsStopped and the loop then DELETED the partial.
        // Require three consecutive misses spanning ~2 s
        // before believing an external deletion; a throwing
        // exists() counts as a miss, not a checker crash that
        // cancels the download scope.
        var misses = 0
        while (isActive) {
            val present = try {
                exists()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
            if (present) {
                misses = 0
                delay(5000)
                continue
            }
            if (++misses < 3) {
                delay(1000)
                continue
            }
            fileMutex.withLock {
                metadata.type = DownloadType.IsStopped
            }
            break
        }
    }

    // Audit-28 #3: the post-join missing-file check gets the
    // same re-check treatment — a single transient false there
    // also deleted a finished/partial file as IsStopped.
    private suspend fun streamGoneConfirmed(stream: StreamData): Boolean {
        repeat(3) { attempt ->
            val present = try {
                stream.exists
            } catch (_: Throwable) {
                false
            }
            if (present) return false
            if (attempt < 2) delay(500L * (attempt + 1))
        }
        return true
    }

    suspend fun downloadThing(
        context: Context,
        link: IDownloadableMinimum,
        name: String,
        folder: String,
        extension: String,
        tryResume: Boolean,
        parentId: Int?,
        createNotificationCallback: (CreateNotificationMetadata) -> Unit,
        parallelConnections: Int = 3,
        /** how many bytes a valid file must be in bytes,
         * this should be different for subtitles and video */
        minimumSize: Long = 100,
        // Audit-27: hard byte cap (subtitles). Without it a
        // subtitle URL serving a video/error blob filled the
        // disk; minimumSize alone never stops a download.
        maximumSize: Long? = null
    ): DownloadStatus = withContext(Dispatchers.IO) {
        if (parallelConnections < 1) {
            return@withContext DOWNLOAD_INVALID_INPUT
        }

        var fileStream: OutputStream? = null
        val metadata = DownloadMetaData(
            totalBytes = 0,
            bytesDownloaded = 0,
            createNotificationCallback = createNotificationCallback,
            id = parentId,
            linkHash = link.url.hashCode(),
            isHLS = false
        )
        try {
            // get the file path
            val (baseFile, basePath) = context.getBasePath()
            val displayName = getDisplayName(name, extension)
            if (baseFile == null) return@withContext DOWNLOAD_BAD_CONFIG

            // set up the download file
            var stream = setupStream(baseFile, name, folder, extension, tryResume)

            fileStream = stream.open()

            metadata.setResumeLength(stream.startAt)
            metadata.type = DownloadType.IsPending

            var items = streamLazy(
                url = link.url.replace(" ", "%20"),
                referer = link.referer,
                startByte = stream.startAt,
                headers = link.headers.appendAndDontOverride(
                    mapOf(
                        "user-agent" to USER_AGENT,
                    )
                )
            )

            // Audit-26 #30 + Audit-27: a declared HTML/JSON
            // type can be an error/geo-block page — but it is
            // also what plenty of legitimate CDNs declare for
            // real mp4/subtitle files, and hard-rejecting it
            // as INVALID_INPUT permanently skipped every such
            // mirror. The header is advisory only now: log
            // it, and let the byte checks decide (minimum
            // size, subtitle maximum, final byte count).
            val declaredType = items.contentType
                ?.substringBefore(';')?.trim()?.lowercase()
            if (declaredType == "text/html" ||
                declaredType == "application/xhtml+xml" ||
                (extension == "mp4" && declaredType == "application/json")
            ) {
                Log.w(
                    TAG,
                    "Suspicious content type $declaredType for .$extension download, continuing"
                )
            }

            // Audit-27: declared total over the cap — do not
            // download the body at all. Same partial-file
            // protection as the too-short branch below.
            if (maximumSize != null && items.totalLength != null &&
                items.totalLength > maximumSize
            ) {
                fileStream.closeQuietly()
                if (stream.startAt <= 0) {
                    metadata.onDelete()
                    stream.delete()
                }
                return@withContext DOWNLOAD_INVALID_INPUT
            }

            // too short file, treat it as a invalid link
            if (items.totalLength != null && items.totalLength < minimumSize) {
                fileStream.closeQuietly()
                // Audit-5 #8: on a RESUME, the partial file belongs
                // to the download, not to this mirror — a mirror
                // answering HEAD with a tiny Content-Length (error
                // or geo-block page) must not destroy it. Skip the
                // delete/onDelete so the next mirror can resume
                // the same partial (DOWNLOAD_INVALID_INPUT has
                // tryNext = true). Fresh downloads keep the
                // cleanup: their just-created stub should not
                // linger.
                if (stream.startAt <= 0) {
                    metadata.onDelete()
                    stream.delete()
                }
                return@withContext DOWNLOAD_INVALID_INPUT
            }

            // Audit-7 #3: the validator stored by the previous
            // run of this download (in the info's extraInfo as
            // "v1:<etag-or-last-modified>"). A changed remote
            // file at the same URL — re-upload, re-encode — used
            // to be resumed blindly on byte offset alone, gluing
            // the new tail onto the old head; the final byte
            // count still matched, so the corrupt hybrid was
            // marked done. The HLS side got its playlist
            // fingerprint in Audit-5 #9; this is the plain-file
            // counterpart.
            // Audit-29 #B4: extraInfo carries two formats —
            // "v1:<validator>" here, "<count>:<bytes>[:<fp>]"
            // for HLS. removePrefix("v1:") on an HLS
            // checkpoint yielded the checkpoint itself as a
            // "validator": with a server validator it merely
            // mismatched (restart), but with NO server
            // validator validatorChanged stayed false and the
            // plain tail was appended onto HLS segments — a
            // corrupt hybrid marked done. Only a v1: value is
            // a validator; a foreign format with a partial
            // present is incompatible content and restarts.
            val storedExtraInfo = if (tryResume && stream.startAt > 0) {
                parentId?.let { id ->
                    context.getKey<DownloadedFileInfo>(
                        KEY_DOWNLOAD_INFO, id.toString(), null
                    )?.extraInfo
                }
            } else null
            val storedValidator = storedExtraInfo
                ?.takeIf { it.startsWith("v1:") }
                ?.removePrefix("v1:")?.takeIf { it.isNotEmpty() }
            val foreignExtraInfo = storedExtraInfo != null &&
                !storedExtraInfo.startsWith("v1:")
            val validatorChanged = foreignExtraInfo ||
                (storedValidator != null &&
                    items.contentValidator != null &&
                    storedValidator != items.contentValidator)

            // if we have an output stream that cant be resumed then we delete the entire file
            // and set up the stream again; the same applies when the
            // partial file is longer than the remote file is now —
            // the remote content changed since the partial download
            // and appending to it would produce a corrupt hybrid
            if (stream.startAt > 0 && (!items.isResumed || validatorChanged ||
                        (items.totalLength != null && stream.startAt > items.totalLength))
            ) {
                fileStream.closeQuietly()
                stream.delete()
                metadata.setResumeLength(0)
                stream = setupStream(baseFile, name, folder, extension, false)
                fileStream = stream.open()
                // Audit-8 #1: the chunk table was built from the
                // OLD resume offset — after this restart every
                // chunk's startByte sat above the write cursor
                // (now 0), so chunks only ever buffered: past
                // 16 MB buffered the jobs spun in the throttle
                // loop forever, below it the download failed
                // having written nothing. Rebuild the table for
                // the fresh stream.
                items = streamLazy(
                    url = link.url.replace(" ", "%20"),
                    referer = link.referer,
                    startByte = stream.startAt,
                    headers = link.headers.appendAndDontOverride(
                        mapOf(
                            "user-agent" to USER_AGENT,
                        )
                    )
                )
            }

            metadata.totalBytes = items.totalLength
            // Audit-24 #11: a Pause/Stop pressed during the
            // probe must not be overwritten back to downloading.
            if (metadata.type != DownloadType.IsPaused &&
                metadata.type != DownloadType.IsStopped
            ) {
                metadata.type = DownloadType.IsDownloading
            }
            metadata.setDownloadFileInfoTemplate(
                DownloadedFileInfo(
                    totalBytes = metadata.approxTotalBytes,
                    relativePath = folder,
                    displayName = displayName,
                    basePath = basePath,
                    // Audit-7 #3: persist the content validator so
                    // the next resume can detect a replaced file.
                    extraInfo = items.contentValidator?.let { "v1:$it" }
                )
            )

            val currentMutex = Mutex()
            val current = (0 until items.size).iterator()

            val fileMutex = Mutex()
            // start to data
            val pendingData: HashMap<Long, LazyStreamDownloadResponse> =
                hashMapOf()
            // Audit-27: set when the mid-stream cap throws, so
            // the final verdict deletes the partial even when
            // bytesWritten itself stayed at/under the cap.
            val exceededMaximum = java.util.concurrent.atomic.AtomicBoolean(false)
            // Audit-28 #4: set when the pause watcher aborts the
            // jobs, so a Resume landing before the join ends
            // still returns PAUSED (retry via resume) instead of
            // a missing-bytes failure verdict.
            val pausedAbort = java.util.concurrent.atomic.AtomicBoolean(false)

            val fileChecker = launchFileChecker({ stream.exists }, fileMutex, metadata)

            val jobs = (0 until parallelConnections).map {
                launch(Dispatchers.IO) {

                    // @downloadexplanation
                    // this may seem a bit complex but it more or less acts as a queue system
                    // imagine we do the downloading [0,3] and it response in the order 0,2,3,1
                    // file: [_,_,_,_] queue: [_,_,_,_] Initial condition
                    // file: [X,_,_,_] queue: [_,_,_,_] + added 0 directly to file
                    // file: [X,_,_,_] queue: [_,_,X,_] + added 2 to queue
                    // file: [X,_,_,_] queue: [_,_,X,X] + added 3 to queue
                    // file: [X,X,_,_] queue: [_,_,X,X] + added 1 directly to file
                    // file: [X,X,X,X] queue: [_,_,_,_] write the queue and remove from it

                    // note that this is a bit more complex compared to hsl as ever segment
                    // will return several bytearrays, and is therefore chained by the byte
                    // so every request has a front and back byte instead of an index
                    // this *requires* that no gap exist due because of resolve
                    val callback: (suspend CoroutineScope.(LazyStreamDownloadResponse) -> Unit) =
                        callback@{ response ->
                            if (!isActive) return@callback
                            // Audit-27: enforce the cap mid-stream
                            // too — a lying/absent Content-Length
                            // must not write past it. Throwing
                            // here fails the chunk via resolve()'s
                            // write-failure path.
                            if (maximumSize != null &&
                                response.endByte > maximumSize
                            ) {
                                exceededMaximum.set(true)
                                throw IOException(
                                    "Download exceeds maximum size $maximumSize"
                                )
                            }
                            // Audit-28 #4: pause aborts instead of
                            // waiting here — waiting held the
                            // socket open behind backpressure for
                            // the whole pause (and starved the
                            // fileChecker, Audit-14 #12). The
                            // unwritten response is re-requested
                            // on resume from the written prefix.
                            if (metadata.type == DownloadType.IsPaused) {
                                throw PausedDownloadException()
                            }
                            // Audit-23 #33: enforce the 16 MB
                            // pending cap DURING a chunk, not
                            // only before taking the next one.
                            // Three jobs could each start a
                            // 10 MiB chunk just under the cap
                            // and buffer ~46 MB on a low-RAM
                            // STB. Delaying the callback pauses
                            // socket reads (backpressure); the
                            // in-order response that drains the
                            // queue always proceeds.
                            while (response.startByte != metadata.bytesWritten &&
                                metadata.bytesDownloaded - metadata.bytesWritten > 16_000_000
                            ) {
                                if (!isActive) return@callback
                                if (metadata.type == DownloadType.IsStopped ||
                                    metadata.type == DownloadType.IsFailed
                                ) {
                                    this.cancel()
                                    return@callback
                                }
                                if (metadata.type == DownloadType.IsPaused) {
                                    throw PausedDownloadException()
                                }
                                delay(100)
                            }
                            fileMutex.withLock {
                                // if stopped then throw
                                if (metadata.type == DownloadType.IsStopped || metadata.type == DownloadType.IsFailed) {
                                    this.cancel()
                                    return@callback
                                }

                                // Audit-24 #24: a redelivered range
                                // must not double-count or overwrite
                                // pending bytes.
                                if (pendingData.containsKey(response.startByte)
                                ) return@callback
                                // Audit-29 B#17: a partially
                                // overlapping redelivery (start <
                                // written < end, e.g. a retry that
                                // resumed mid-buffer) was dropped
                                // whole, leaving a gap the final
                                // completeness check failed on.
                                // Trim the already-written prefix
                                // and write the tail.
                                val overlap = metadata.bytesWritten - response.startByte
                                if (overlap >= response.size) return@callback
                                val trim = if (overlap > 0) overlap.toInt() else 0
                                val responseSize = response.size - trim

                                if (response.startByte + trim == metadata.bytesWritten) {
                                    // if we are first in the queue then write it directly
                                    fileStream.write(
                                        response.bytes,
                                        trim,
                                        responseSize.toInt()
                                    )
                                    metadata.addBytes(responseSize)
                                    metadata.addBytesWritten(responseSize)
                                } else {
                                    // otherwise append to queue, we need to clone the bytes as they will be overridden otherwise
                                    // Audit-26 #17: clone only the
                                    // response slice. clone() copied
                                    // the whole reusable buffer
                                    // (bufferSize) for every queued
                                    // response, including the short
                                    // tail read of each chunk — up to
                                    // 16 MB of pending data carried
                                    // the padding with it.
                                    pendingData[response.startByte + trim] =
                                        response.copy(
                                            bytes = response.bytes.copyOfRange(
                                                trim,
                                                trim + responseSize.toInt()
                                            ),
                                            startByte = response.startByte + trim
                                        )
                                    metadata.addBytes(responseSize)
                                }

                                while (true) {
                                    // remove the current queue start, so no possibility of
                                    // while(true) { continue } in case size = 0, and removed extra
                                    // garbage
                                    val pending = pendingData.remove(metadata.bytesWritten) ?: break

                                    val size = pending.size

                                    fileStream.write(
                                        pending.bytes,
                                        0,
                                        size.toInt()
                                    )
                                    metadata.addBytesWritten(size)
                                }
                            }
                        }

                    // Reuse a download buffer to decrease unnecessary alloc
                    val buffer = ByteArray(items.bufferSize)

                    // This will take up the first available job and resolve
                    while (true) {
                        if (!isActive) return@launch
                        // Audit-28 #4: paused jobs end the attempt.
                        if (metadata.type == DownloadType.IsPaused) return@launch

                        var isTooFarAhead = false
                        fileMutex.withLock {
                            if (metadata.type == DownloadType.IsStopped
                                || metadata.type == DownloadType.IsFailed
                            ) return@launch

                            // Limit RAM usage by throttling if too much data is downloaded but not yet written to disk
                            // 16MB limit (Audit-3 #7: 50MB of buffered segments risks OOM on low-RAM STBs)
                            if (metadata.bytesDownloaded - metadata.bytesWritten > 16_000_000) {
                                isTooFarAhead = true
                            }
                        }

                        if (isTooFarAhead) {
                            delay(500)
                            continue
                        }

                        // mutex just in case, we never want this to fail due to multithreading
                        val index = currentMutex.withLock {
                            if (!current.hasNext()) return@launch
                            current.nextInt()
                        }

                        // in case something has gone wrong set to failed if the fail is not caused by
                        // user cancellation
                        val resolved = try {
                            items.resolveSafe(
                                index,
                                buffer = buffer,
                                isPaused = {
                                    metadata.type == DownloadType.IsPaused
                                },
                                callback = callback
                            )
                        } catch (_: PausedDownloadException) {
                            return@launch
                        }
                        if (!resolved) {
                            fileMutex.withLock {
                                if (metadata.type != DownloadType.IsStopped &&
                                    metadata.type != DownloadType.IsPaused
                                ) {
                                    metadata.type = DownloadType.IsFailed
                                }
                            }
                            return@launch
                        }
                    }
                }
            }

            // fast stop as the jobs may be in a slow request
            metadata.setOnStop {
                jobs.cancel()
            }

            // Audit-28 #4: pause watcher — close the active
            // response streams so a stalled read releases its
            // socket now, not at server timeout. Jobs then end
            // via PausedDownloadException / the paused checks.
            val pauseWatcher = launch(Dispatchers.IO) {
                while (isActive) {
                    if (metadata.type == DownloadType.IsPaused) {
                        pausedAbort.set(true)
                        items.closeActiveStreams()
                        break
                    }
                    delay(100)
                }
            }

            // Audit-26 #88: cancellation finally — if this
            // scope is cancelled while joining, the child jobs
            // and the file checker must still be stopped and
            // joined before metadata.close() in the outer
            // finally, or the checker can write IsStopped over
            // the terminal state (Audit-13 #5) and writers can
            // race the stream close. NonCancellable lets the
            // join complete during cancellation.
            try {
                jobs.join()
            } finally {
                // Audit-29 #B5: the writer jobs and the pause
                // watcher were cancelled but never joined on
                // the cancellation path — only the file
                // checker was. A writer still inside a
                // blocking fileStream.write (or holding
                // fileMutex) then raced the outer finally's
                // stream close and metadata.close() checkpoint
                // persist: writes landed after close, or the
                // persisted checkpoint described bytes the
                // closed stream never flushed. Join them all,
                // non-cancellably, before returning.
                jobs.cancel()
                pauseWatcher.cancel()
                fileChecker.cancel()
                withContext(kotlinx.coroutines.NonCancellable) {
                    jobs.join()
                    pauseWatcher.join()
                    fileChecker.join()
                }
            }

            // jobs are finished so we don't want to stop them anymore
            metadata.removeStopListener()
            // Audit-28 #4: paused attempt ends here with the
            // partial kept (pending bytes dropped; resume
            // re-requests from the written prefix, restarting
            // from zero when the server cannot Range). A stop
            // or failure racing the pause still wins below.
            if ((pausedAbort.get() ||
                    metadata.type == DownloadType.IsPaused) &&
                metadata.type != DownloadType.IsStopped &&
                metadata.type != DownloadType.IsFailed
            ) {
                return@withContext DOWNLOAD_PAUSED
            }
            if (streamGoneConfirmed(stream)) metadata.type = DownloadType.IsStopped

            // Audit-27: final cap verdict before the failure
            // return — the mid-stream cap throw lands here as
            // IsFailed, and the over-cap file must not remain
            // behind as a "subtitle".
            if (maximumSize != null &&
                (exceededMaximum.get() || metadata.bytesWritten > maximumSize)
            ) {
                fileStream.closeQuietly()
                metadata.onDelete()
                stream.delete()
                return@withContext DOWNLOAD_INVALID_INPUT
            }

            if (metadata.type == DownloadType.IsFailed) {
                return@withContext metadata.failedStatus()
            }

            if (metadata.type == DownloadType.IsStopped) {
                // we need to close before delete
                fileStream.closeQuietly()
                metadata.onDelete()
                stream.delete()
                return@withContext DOWNLOAD_STOPPED
            }

            // in case the head request lies about content-size,
            // then we don't want shit output
            if (metadata.bytesWritten < minimumSize) {
                // we need to close before delete
                fileStream.closeQuietly()
                metadata.onDelete()
                stream.delete()
                return@withContext DOWNLOAD_INVALID_INPUT
            }

            // a connection dying mid-stream is swallowed by resolve()
            // as if it were EOF, so when the total size is known a
            // short byte count means the file is truncated: fail it
            // (the partial file is kept for resume, like other
            // failures) instead of reporting success
            val knownTotal = metadata.totalBytes
            // Audit-26 #30: a pending gap means missing bytes
            // in the middle regardless of whether the total was
            // known (the old check only looked when it was).
            // Audit-27: overshoot past the declared total is
            // NOT a failure anymore. Hosts understate
            // Content-Length on HEAD (or answer it for a
            // different encode) while serving the real, longer
            // file; failing it trapped the download in a
            // resume/restart loop against a complete file.
            // With no pending gap and every chunk resolved to
            // EOF, the written bytes are the file.
            if (pendingData.isNotEmpty() ||
                (knownTotal != null && metadata.bytesWritten < knownTotal)
            ) {
                metadata.type = DownloadType.IsFailed
                return@withContext metadata.failedStatus()
            }
            if (knownTotal != null && metadata.bytesWritten > knownTotal) {
                Log.w(
                    TAG,
                    "Download overshoot: wrote ${metadata.bytesWritten} bytes, declared $knownTotal"
                )
                metadata.totalBytes = metadata.bytesWritten
            }

            metadata.type = DownloadType.IsDone
            return@withContext DOWNLOAD_SUCCESS
        } catch (e: IOException) {
            // some sort of IO error, this should not happened
            // we just rethrow it
            logError(e)
            throw e
        } catch (e: CancellationException) {
            // Audit-14 #10: rethrow cancellation — the catch-all
            // below turned a scope cancellation into a failure
            // verdict the Audit-13 #17 guard upstream never saw.
            throw e
        } catch (t: Throwable) {
            // some sort of network error, will error
            logError(t)
            // note that when failing we don't want to delete the file,
            // only user interaction has that power
            metadata.type = DownloadType.IsFailed
            return@withContext metadata.failedStatus()
        } finally {
            fileStream?.closeQuietly()
            metadata.close()
        }
    }

    // Audit-5 #9: stable identity of a playlist's segment list —
    // SHA-256 over each segment's URL path (query stripped, since
    // signed tokens rotate between fetches of identical content)
    // and duration, truncated to 16 hex chars.
    private fun hlsPlaylistFingerprint(links: List<M3u8Helper2.TsLink>): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        for (link in links) {
            digest.update(link.url.substringBefore('?').toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update((link.time?.toString() ?: "").toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }.take(16)
    }

    @OptIn(Prerelease::class)
    private suspend fun downloadHLS(
        context: Context,
        link: ExtractorLink,
        name: String,
        folder: String,
        parentId: Int?,
        startIndex: Int?,
        startBytes: Long?,
        startFingerprint: String?,
        createNotificationCallback: (CreateNotificationMetadata) -> Unit,
        parallelConnections: Int = 3
    ): DownloadStatus = withContext(Dispatchers.IO) {
        if (parallelConnections < 1) return@withContext DOWNLOAD_INVALID_INPUT

        val metadata = DownloadMetaData(
            createNotificationCallback = createNotificationCallback,
            id = parentId,
            linkHash = link.url.hashCode(),
            isHLS = true
        )
        var fileStream: OutputStream? = null
        try {
            val extension = "mp4"

            // the start .ts index
            var startAt = startIndex ?: 0

            // set up the file data
            val (baseFile, basePath) = context.getBasePath()
            if (baseFile == null) return@withContext DOWNLOAD_BAD_CONFIG

            val displayName = getDisplayName(name, extension)
            var stream =
                setupStream(baseFile, name, folder, extension, startAt > 0)

            if (!stream.resume) {
                startAt = 0
            } else if (startBytes == null || stream.startAt != startBytes) {
                // Audit-4 #1: the file length does not match the
                // persisted (segment count, byte length) checkpoint —
                // an abrupt kill left extra segments in the tail, or
                // this is a legacy count-only entry. The excess tail
                // cannot be located or trusted, so restart this file
                // from zero instead of appending duplicate segments
                // after it. Clean pauses/stops persist the exact final
                // checkpoint in close(), so they still resume fully.
                stream = setupStream(baseFile, name, folder, extension, false)
                startAt = 0
            }
            fileStream = stream.open()

            // push the metadata
            metadata.setResumeLength(stream.startAt)
            metadata.setHlsCheckpoint(startAt, stream.startAt)
            // Audit-28 #1: carry the stored fingerprint until the
            // new playlist is proven (fetched, non-empty, checked
            // below). setDownloadFileInfoTemplate persists at once,
            // and with a null fingerprint it overwrote the stored
            // "count:bytes:fingerprint" with "count:bytes" — a
            // failed/empty playlist fetch (or process death) then
            // lost the only proof of which playlist the partial
            // prefix belongs to, and the next resume appended
            // blindly.
            metadata.hlsPlaylistFingerprint = startFingerprint
            metadata.hlsProgress = startAt
            metadata.hlsWrittenProgress = startAt
            metadata.type = DownloadType.IsPending
            metadata.setDownloadFileInfoTemplate(
                DownloadedFileInfo(
                    totalBytes = 0,
                    relativePath = folder,
                    displayName = displayName,
                    basePath = basePath
                )
            )

            // do the initial get request to fetch the segments
            val m3u8 = M3u8Helper.M3u8Stream(
                link.url, link.quality, link.headers.appendAndDontOverride(
                    mapOf(
                        "user-agent" to USER_AGENT,
                    ) + if (link.referer.isNotBlank()) mapOf("referer" to link.referer) else emptyMap()
                )
            )

            val items = M3u8Helper2.hslLazy(m3u8, selectBest = true, requireAudio = true)

            // Audit-7 #20: a valid-but-EMPTY playlist (no
            // segments at all) used to sail through: the segment
            // loop ran zero times and the final completeness
            // check compared 0 < 0, so a 0-byte file was marked
            // done. An empty playlist is an invalid link — fail
            // it so the next mirror is tried.
            if (items.size == 0) {
                fileStream?.closeQuietly()
                if (stream.startAt <= 0) {
                    metadata.onDelete()
                    stream.delete()
                }
                return@withContext DOWNLOAD_INVALID_INPUT
            }

            // Audit-5 #9: verify the playlist is still the one the
            // checkpoint was written for. The m3u8 URL is stable
            // and unsigned; if the provider swapped the encode or
            // trimmed segments between sessions, resuming would
            // append the new playlist's segments onto the old
            // prefix (a hybrid, unplayable file) — or, when the
            // new playlist is shorter than startAt, declare the
            // stale file done. The fingerprint covers segment URL
            // paths (query stripped: tokens rotate) and durations.
            val playlistFingerprint = hlsPlaylistFingerprint(items.allTsLinks)
            if (startAt > 0 && startFingerprint != null &&
                startFingerprint != playlistFingerprint
            ) {
                fileStream?.closeQuietly()
                stream = setupStream(baseFile, name, folder, extension, false)
                fileStream = stream.open()
                startAt = 0
                metadata.setResumeLength(0)
                metadata.setHlsCheckpoint(0, 0)
                metadata.hlsProgress = 0
                metadata.hlsWrittenProgress = 0
                // Audit-28 #1: adopt the new fingerprint only
                // after the restart actually happened. Assigning
                // it before setupStream paired the OLD checkpoint
                // with the NEW fingerprint in close()'s persist
                // when the restart threw.
                metadata.hlsPlaylistFingerprint = playlistFingerprint
            }

            // Audit-6 #4: entries WITHOUT a fingerprint (written
            // by <= v4.9.14, or the process died before the first
            // persist) skip the check above, and nothing else
            // validated the checkpoint against this playlist: a
            // startAt beyond the segment count made the segment
            // iterator empty and hlsWrittenProgress == startAt
            // pass the final completeness check, declaring a
            // stale file from a longer, different playlist done.
            // A checkpoint that cannot belong to this playlist
            // restarts the download, fingerprint or not.
            if (startAt > items.size) {
                fileStream?.closeQuietly()
                stream = setupStream(baseFile, name, folder, extension, false)
                fileStream = stream.open()
                startAt = 0
                metadata.setResumeLength(0)
                metadata.setHlsCheckpoint(0, 0)
                metadata.hlsProgress = 0
                metadata.hlsWrittenProgress = 0
            }

            // Audit-28 #1: the playlist is proven now and the
            // checkpoint either belongs to it or was reset
            // above, so the fingerprint may be adopted (first
            // download, legacy entry, or matching resume).
            metadata.hlsPlaylistFingerprint = playlistFingerprint
            metadata.hlsTotal = items.size
            // Audit-24 #11: a Pause/Stop pressed during the
            // probe must not be overwritten back to downloading.
            if (metadata.type != DownloadType.IsPaused &&
                metadata.type != DownloadType.IsStopped
            ) {
                metadata.type = DownloadType.IsDownloading
            }

            val currentMutex = Mutex()
            val current = (startAt until items.size).iterator()

            val fileMutex = Mutex()
            val pendingData: HashMap<Int, ByteArray> = hashMapOf()
            // Audit-25 #22: segment fetches in flight right now.
            // Their bytes are not counted in bytesDownloaded
            // until resolveLinkSafe returns, so the pending-bytes
            // throttle below was blind to them: every parallel
            // job could hold a whole segment in RAM while the
            // throttle saw an empty buffer.
            val inFlightFetches = java.util.concurrent.atomic.AtomicInteger(0)
            // Audit-28 #4: see the plain-file pausedAbort.
            val pausedAbort = java.util.concurrent.atomic.AtomicBoolean(false)

            val fileChecker = launchFileChecker({ stream.exists }, fileMutex, metadata)

            // see @downloadexplanation for explanation of this download strategy,
            // this keeps all jobs working at all times,
            // does several connections in parallel instead of a regular for loop to improve
            // download speed
            // Audit-27: cap HLS segment concurrency at 2
            // regardless of the connections preference — each
            // in-flight segment is a whole ByteArray in RAM,
            // and segment size is unknown until fetched.
            val hlsParallelConnections = parallelConnections.coerceAtMost(2)
            val jobs = (0 until hlsParallelConnections).map {
                launch(Dispatchers.IO) {
                    while (true) {
                        if (!isActive) return@launch

                        var isTooFarAhead = false
                        fileMutex.withLock {
                            if (metadata.type == DownloadType.IsStopped
                                || metadata.type == DownloadType.IsFailed
                            ) return@launch

                            // Limit RAM usage by throttling if too much data is downloaded but not yet written to disk
                            // 16MB limit (Audit-3 #7: 50MB of buffered segments risks OOM on low-RAM STBs)
                            // Audit-25 #22: also reserve room for
                            // the segments being fetched right now
                            // (estimated at the average segment
                            // size so far) — pending bytes alone
                            // let every parallel job buffer a
                            // whole segment past the limit. The
                            // next-needed segment is always among
                            // the in-flight ones (claims are in
                            // order), so waiting here cannot
                            // deadlock the drain.
                            val pendingBytes =
                                metadata.bytesDownloaded - metadata.bytesWritten
                            val avgSegmentBytes = if (metadata.hlsProgress > 0) {
                                metadata.bytesDownloaded / metadata.hlsProgress
                            } else {
                                16_000_000L
                            }
                            // Audit-27: estimated total budget
                            // 32 MB -> 16 MB. Whole segments
                            // live in RAM; with 64 MB segments
                            // the old budget let 3 fetches hold
                            // ~192 MB before the throttle saw
                            // a single pending byte.
                            if (pendingBytes > 16_000_000 ||
                                (inFlightFetches.get() > 0 &&
                                    pendingBytes + inFlightFetches.get() * avgSegmentBytes > 16_000_000)
                            ) {
                                isTooFarAhead = true
                            }
                        }

                        if (isTooFarAhead) {
                            delay(500)
                            continue
                        }

                        // Audit-28 #4: pause ends the attempt
                        // (checkpoint kept, unwritten segments
                        // dropped and re-fetched on resume)
                        // instead of holding jobs/connections
                        // open for the whole pause.
                        if (metadata.type == DownloadType.IsPaused) return@launch
                        if (metadata.type == DownloadType.IsStopped ||
                            metadata.type == DownloadType.IsFailed
                        ) return@launch

                        val index = currentMutex.withLock {
                            if (!current.hasNext()) return@launch
                            current.nextInt()
                        }

                        // in case something has gone wrong set to failed if the fail is not caused by
                        // user cancellation
                        inFlightFetches.incrementAndGet()
                        val bytes = try {
                            // Audit-26 #16: 429/503-aware retry.
                            resolveHlsSegment(items, index) {
                                metadata.type == DownloadType.IsPaused
                            }
                        } catch (_: PausedDownloadException) {
                            // Audit-29 #B1: see resolveHlsSegment.
                            return@launch
                        } finally {
                            inFlightFetches.decrementAndGet()
                        } ?: run {
                            fileMutex.withLock {
                                // Audit-29 #B1: a failure that
                                // raced the pause abort (watcher
                                // cancelled the fetch, library
                                // surfaced it as a plain failure)
                                // is a pause, even if Resume
                                // already flipped the type back.
                                if (metadata.type != DownloadType.IsStopped &&
                                    metadata.type != DownloadType.IsPaused &&
                                    !pausedAbort.get()
                                ) {
                                    metadata.type = DownloadType.IsFailed
                                }
                            }
                            return@launch
                        }

                        // Audit-28 #4: segment fetched across a
                        // pause is discarded, not written; the
                        // checkpoint never advanced past it, so
                        // resume re-fetches it exactly once.
                        if (metadata.type == DownloadType.IsPaused) return@launch
                        fileMutex.withLock {
                            try {
                                // if stopped then break to delete
                                if (metadata.type == DownloadType.IsStopped || metadata.type == DownloadType.IsFailed || !isActive) return@launch

                                if (index < metadata.hlsWrittenProgress ||
                                    pendingData.containsKey(index)
                                ) return@withLock
                                val segmentLength = bytes.size.toLong()

                                // directly write the bytes if you are first
                                if (metadata.hlsWrittenProgress == index) {
                                    fileStream.write(bytes)

                                    metadata.addSegment(segmentLength)
                                    metadata.addBytesWritten(segmentLength)
                                    metadata.setWrittenSegment(index)
                                } else {
                                    // no need to clone as there will be no modification of this bytearray
                                    pendingData[index] = bytes
                                    metadata.addSegment(segmentLength)
                                }

                                // write the cached bytes submitted by other threads
                                while (true) {
                                    val cache =
                                        pendingData.remove(metadata.hlsWrittenProgress) ?: break
                                    val cacheLength = cache.size.toLong()

                                    fileStream.write(cache)

                                    metadata.addBytesWritten(cacheLength)
                                    metadata.setWrittenSegment(metadata.hlsWrittenProgress)
                                }
                            } catch (e: CancellationException) {
                                // Audit-14 #10: not a write fail.
                                throw e
                            } catch (t: Throwable) {
                                // this is in case of write fail
                                logError(t)
                                if (metadata.type != DownloadType.IsStopped &&
                                    metadata.type != DownloadType.IsPaused
                                ) {
                                    metadata.type = DownloadType.IsFailed
                                }
                            }
                        }
                    }
                }
            }

            // fast stop as the jobs may be in a slow request
            metadata.setOnStop {
                jobs.cancel()
            }

            // Audit-28 #4: pause watcher cancels the segment
            // jobs. An in-flight segment fetch inside the
            // library cannot be socket-closed from here; its
            // result is discarded by the paused checks and the
            // checkpoint never advanced, so resume re-fetches.
            val pauseWatcher = launch(Dispatchers.IO) {
                while (isActive) {
                    if (metadata.type == DownloadType.IsPaused) {
                        pausedAbort.set(true)
                        jobs.cancel()
                        break
                    }
                    delay(100)
                }
            }

            // Audit-26 #88: cancellation finally — if this
            // scope is cancelled while joining, the child jobs
            // and the file checker must still be stopped and
            // joined before metadata.close() in the outer
            // finally, or the checker can write IsStopped over
            // the terminal state (Audit-13 #5) and writers can
            // race the stream close. NonCancellable lets the
            // join complete during cancellation.
            try {
                jobs.join()
            } finally {
                // Audit-29 #B5: the writer jobs and the pause
                // watcher were cancelled but never joined on
                // the cancellation path — only the file
                // checker was. A writer still inside a
                // blocking fileStream.write (or holding
                // fileMutex) then raced the outer finally's
                // stream close and metadata.close() checkpoint
                // persist: writes landed after close, or the
                // persisted checkpoint described bytes the
                // closed stream never flushed. Join them all,
                // non-cancellably, before returning.
                jobs.cancel()
                pauseWatcher.cancel()
                fileChecker.cancel()
                withContext(kotlinx.coroutines.NonCancellable) {
                    jobs.join()
                    pauseWatcher.join()
                    fileChecker.join()
                }
            }

            metadata.removeStopListener()

            // Audit-28 #4: paused attempt, partial + checkpoint
            // kept for the resume retry. Stop/failure racing
            // the pause still wins below.
            if ((pausedAbort.get() ||
                    metadata.type == DownloadType.IsPaused) &&
                metadata.type != DownloadType.IsStopped &&
                metadata.type != DownloadType.IsFailed
            ) {
                return@withContext DOWNLOAD_PAUSED
            }
            if (streamGoneConfirmed(stream)) metadata.type = DownloadType.IsStopped

            if (metadata.type == DownloadType.IsFailed) {
                return@withContext metadata.failedStatus()
            }

            if (metadata.type == DownloadType.IsStopped) {
                // we need to close before delete
                fileStream.closeQuietly()
                metadata.onDelete()
                stream.delete()
                return@withContext DOWNLOAD_STOPPED
            }

            // Fork fix (audit #13, moved to the right function in
            // audit sesi 15 #2): never declare an HLS download done
            // while segments are missing. A segment dropped on a
            // cancellation race used to leave a hole in the file yet
            // report success, and the file was never resumed.
            if (metadata.hlsWrittenProgress < items.size ||
                pendingData.isNotEmpty() ||
                metadata.bytesWritten <= 0
            ) {
                // Audit-26 #30: all segments "written" but zero
                // bytes (or unwritten pending segments) is not
                // a finished file.
                metadata.type = DownloadType.IsFailed
                return@withContext metadata.failedStatus()
            }

            // Audit-25 #23: a live playlist (no #EXT-X-ENDLIST)
            // only listed the segments available at fetch time;
            // writing all of them is a snapshot, not a finished
            // download. Marking it IsDone discarded the resume
            // package and the rest of the stream was never
            // fetched. Fail it instead (partial file and resume
            // package kept, no immediate retry of the same
            // snapshot, no next mirror — this mirror is fine,
            // the stream simply has not ended).
            if (items.isLive) {
                metadata.type = DownloadType.IsFailed
                return@withContext DownloadStatus(
                    retrySame = false, tryNext = false, success = false
                )
            }

            metadata.type = DownloadType.IsDone
            return@withContext DOWNLOAD_SUCCESS
        } catch (e: CancellationException) {
            // Audit-14 #10: not a failure.
            throw e
        } catch (t: Throwable) {
            logError(t)
            metadata.type = DownloadType.IsFailed
            return@withContext metadata.failedStatus()
        } finally {
            fileStream?.closeQuietly()
            metadata.close()
        }
    }

    private fun getDisplayName(name: String, extension: String): String {
        return "$name.$extension"
    }

    // Audit-26 #16: HLS segment fetch with 429/503 backoff.
    // The library's resolveLinkSafe fails fast on
    // ErrorLoadingException (permanent content failures), but
    // a rate-limit/unavailable answer arrives as the same
    // exception type with the status in its message
    // ("Segment answered HTTP 429"). Until the library grows
    // a typed status (group C), parse it here and retry only
    // those; every other failure keeps the old semantics
    // (generic transient errors: 3 tries, 3 s apart).
    private suspend fun resolveHlsSegment(
        items: M3u8Helper2.LazyHlsDownloadData,
        index: Int,
        isPaused: () -> Boolean,
    ): ByteArray? {
        var transientTries = 0
        var rateLimitRetries = 0
        while (true) {
            // Audit-28 #4: no segment fetch/retry while paused.
            // Audit-29 #B1: signal the pause as a pause, not
            // as a null segment. The null was indistinguishable
            // from a genuine segment failure, and a Resume
            // landing before the caller inspected it flipped
            // metadata.type back to IsDownloading — the
            // caller's "not paused, so Failed" check then
            // marked the whole download Failed for what was
            // only a pause.
            if (isPaused()) throw PausedDownloadException()
            try {
                val bytes = items.resolveLink(index)
                // Audit-29 B#31: an empty 200 segment advanced
                // progress and the checkpoint, so resume skipped
                // it forever and the finished file silently
                // missed a segment. Retry it as transient.
                if (bytes.isEmpty()) {
                    if (++transientTries >= 3) return null
                    delay(3000)
                    continue
                }
                return bytes
            } catch (e: CancellationException) {
                throw e
            } catch (e: Error) {
                throw e
            } catch (_: IllegalArgumentException) {
                return null
            } catch (e: com.lagradost.cloudstream3.ErrorLoadingException) {
                val code = Regex("HTTP ([0-9]{3})")
                    .find(e.message ?: "")?.groupValues?.get(1)?.toIntOrNull()
                if (code != 429 && code != 503) return null
                if (++rateLimitRetries > 5) return null
                delay((3000L shl (rateLimitRetries - 1)).coerceAtMost(30_000L))
            } catch (_: Throwable) {
                if (++transientTries >= 3) return null
                delay(3000)
            }
        }
    }

    private suspend fun downloadSingleEpisode(
        context: Context,
        source: String?,
        folder: String?,
        ep: DownloadEpisodeMetadata,
        link: ExtractorLink,
        notificationCallback: (Int, Notification) -> Unit,
        tryResume: Boolean = false,
    ): DownloadStatus {
        // no support for these file formats
        if (link.type == ExtractorLinkType.MAGNET || link.type == ExtractorLinkType.TORRENT || link.type == ExtractorLinkType.DASH) {
            return DOWNLOAD_INVALID_INPUT
        }

        val name = getFileName(context, ep)

        // Make sure this is cancelled when download is done or cancelled.
        val extractorJob = ioSafe {
            if (link.extractorData != null) {
                getApiFromNameNull(link.source)?.extractorVerifierJob(link.extractorData)
            }
        }

        val callback: (CreateNotificationMetadata) -> Unit = { meta ->
            main {
                createDownloadNotification(
                    context,
                    source,
                    link.name,
                    ep,
                    meta.type,
                    meta.bytesDownloaded,
                    meta.bytesTotal,
                    notificationCallback,
                    meta.hlsProgress,
                    meta.hlsTotal,
                    meta.bytesPerSecond
                )
            }
        }

        try {
            when (link.type) {
                ExtractorLinkType.M3U8 -> {
                    // Audit-4 #1: extraInfo stores the resume checkpoint
                    // as "<segment count>:<file byte length>". Legacy
                    // entries hold only the count; their byte length is
                    // null, which makes downloadHLS restart that one
                    // partial file instead of trusting its tail.
                    val savedInfo = if (tryResume) {
                        context.getKey<DownloadedFileInfo>(
                            KEY_DOWNLOAD_INFO,
                            ep.id.toString(),
                            null
                        )?.extraInfo
                    } else null
                    // Audit-5 #9: split-based parse — extraInfo is
                    // "<count>:<bytes>[:<playlist fingerprint>]".
                    // Audit-29 #B4: a plain-file "v1:<validator>"
                    // extraInfo must not parse as a checkpoint
                    // (a numeric validator could otherwise pose
                    // as count/bytes and append HLS segments
                    // onto a plain partial). Foreign format =
                    // no checkpoint = restart from zero.
                    val infoParts = savedInfo
                        ?.takeIf {
                            it.matches(
                                Regex("\\d+(:\\d+(:[0-9a-fA-F]+)?)?")
                            )
                        }
                        ?.split(':')
                    val startIndex = infoParts?.getOrNull(0)?.toIntOrNull()
                    val startBytes = infoParts?.getOrNull(1)?.toLongOrNull()
                    val startFingerprint = infoParts?.getOrNull(2)

                    return downloadHLS(
                        context,
                        link,
                        name,
                        folder ?: "",
                        ep.id,
                        startIndex,
                        startBytes,
                        startFingerprint,
                        callback, parallelConnections = maxConcurrentConnections(context)
                    )
                }

                ExtractorLinkType.VIDEO -> {
                    return downloadThing(
                        context,
                        link,
                        name,
                        folder ?: "",
                        "mp4",
                        tryResume,
                        ep.id,
                        callback,
                        parallelConnections = maxConcurrentConnections(context),
                        /** We require at least 10 MB video files */
                        minimumSize = (1 shl 20) * 10
                    )
                }

                else -> throw IllegalArgumentException("Unsupported download type")
            }
        } catch (e: CancellationException) {
            // Audit-13 #17: a cancelled scope (service
            // teardown) is not a failed download — converting
            // it to DOWNLOAD_FAILED gave it retry semantics,
            // so the mirror loop kept spinning during shutdown
            // and the download ended up marked failed.
            throw e
        } catch (_: Throwable) {
            return DOWNLOAD_FAILED
        } finally {
            // Audit-26 #88: wait for the verifier job to
            // actually stop, even during cancellation, so it
            // cannot outlive the download it belongs to.
            withContext(kotlinx.coroutines.NonCancellable) {
                // Audit-29 B#19: a plugin verifier that ignores
                // cancellation hung this join forever — the
                // finished download never released its slot.
                // Bound the wait; the stray job is detached.
                kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                    extractorJob.cancelAndJoin()
                }
            }
        }
    }


    // Audit-4 #39: getDownloadFileInfo pays a SAF provider query
    // (lengthOrThrow) per call, and the downloads screen calls it
    // once per episode on every refresh — N Binder round-trips to
    // the storage provider for data that cannot change while no
    // download is running. Successful results for ids with no
    // live download session are cached for a short TTL; active
    // downloads (present in downloadStatus) always query fresh
    // because their file length is still growing, misses are
    // never cached so deletions show up immediately, and the
    // app's own delete path evicts explicitly.
    private data class CachedFileInfo(
        val result: DownloadedFileInfoResult,
        val atMs: Long
    )

    private val fileInfoCache =
        java.util.concurrent.ConcurrentHashMap<Int, CachedFileInfo>()

    private const val FILE_INFO_CACHE_TTL_MS = 15_000L

    fun getDownloadFileInfo(
        context: Context,
        id: Int,
        // Audit-18 #8: decision callers (the queue's
        // is-it-complete check) must not trust the 15 s cache:
        // a file deleted outside the app within the TTL made
        // the tap a silent no-op. Display callers keep the
        // cache; the fresh result still refills it.
        forceRefresh: Boolean = false,
    ): DownloadedFileInfoResult? {
        // Audit-4 #39: see fileInfoCache. (containsKey, not `in`:
        // downloadStatus is a ConcurrentHashMap, whose legacy
        // contains() means containsValue — Kotlin rejects it.)
        val cacheable = !downloadStatus.containsKey(id)
        if (cacheable && !forceRefresh) {
            val cached = fileInfoCache[id]
            if (cached != null &&
                System.currentTimeMillis() - cached.atMs < FILE_INFO_CACHE_TTL_MS
            ) {
                return cached.result
            }
            // Audit-8 #10: an expired entry used to stay in the
            // map forever (only the app's own delete path ever
            // removed one), so the cache grew by one entry per
            // downloaded episode ever displayed, for the whole
            // process lifetime. Evict on expiry; the re-fetch
            // below re-inserts on success.
            if (cached != null) fileInfoCache.remove(id)
        }
        try {
            val info =
                context.getKey<DownloadedFileInfo>(KEY_DOWNLOAD_INFO, id.toString())
                    ?: run {
                        fileInfoCache.remove(id)
                        return null
                    }
            val file = info.toFile(context) ?: run {
                fileInfoCache.remove(id)
                return null
            }

            // Audit-3 #38: the old code paid a separate SAF exists()
            // provider query per episode on every stats refresh, on
            // top of the length query below. lengthOrThrow() already
            // throws for a missing file, which the catch turns into
            // the same null result.
            // Audit-25 #3: HLS entries store the segment
            // checkpoint in extraInfo ("count:bytes[:fp]") and
            // an estimated totalBytes; plain entries store a
            // "v1:" validator or nothing and an exact total.
            val totalIsEstimate = info.extraInfo?.matches(
                Regex("""\d+(:\d+(:[0-9a-fA-F]+)?)?""")
            ) == true
            // Legacy HLS entries have no completion marker.
            // A partial HLS file always keeps its resume/queue
            // package (pause/failure/kill) or is deleted (stop),
            // while a finished one has both removed — so no
            // package means the legacy file was completed.
            val isComplete = info.isComplete == true ||
                (info.isComplete == null && totalIsEstimate &&
                    getDownloadResumePackage(context, id) == null &&
                    getDownloadQueuePackage(context, id) == null)
            // Audit-30 B6: a flaky SAF provider can report a
            // negative/unknown length (the resume path already
            // refuses it, Audit-29 B#11); serving it as a real
            // file length painted negative progress and fed
            // the completeness decision. Unknown = no info.
            val fileLength = file.lengthOrThrow()
            if (fileLength < 0L) {
                fileInfoCache.remove(id)
                return null
            }
            val result = DownloadedFileInfoResult(
                fileLength,
                info.totalBytes.coerceAtLeast(0L),
                file.uriOrThrow(),
                totalIsEstimate = totalIsEstimate,
                isComplete = isComplete
            )
            // Audit-4 #39: see fileInfoCache.
            // Audit-29 B#28: cacheable was decided before the
            // fetch; a download that started AND finished during
            // it evicted in close(), then this stale pre-download
            // result was inserted after the evict and served for
            // the TTL. Re-check at insert time.
            if (cacheable && !downloadStatus.containsKey(id)) {
                // Audit-26 #88: bound the cache. Expired entries
                // were only evicted when their own id was read
                // again, so one entry per episode ever displayed
                // accumulated for the process lifetime.
                if (fileInfoCache.size >= 256) {
                    val now = System.currentTimeMillis()
                    // Collection.removeIf is API 24+; minSdk is 23.
                    fileInfoCache.entries
                        .filter { now - it.value.atMs >= FILE_INFO_CACHE_TTL_MS }
                        .forEach { fileInfoCache.remove(it.key) }
                    if (fileInfoCache.size >= 256) {
                        fileInfoCache.keys.take(
                            fileInfoCache.size - 255
                        ).forEach { fileInfoCache.remove(it) }
                    }
                }
                fileInfoCache[id] = CachedFileInfo(result, System.currentTimeMillis())
            }
            return result
        } catch (e: Exception) {
            logError(e)
            // Audit-19 #11: evict here too — the two null
            // paths above already do, and this is the path a
            // file deleted outside the app takes, so a stale
            // success entry otherwise kept showing it as
            // present until the TTL expired.
            fileInfoCache.remove(id)
            return null
        }
    }

    fun deleteFilesAndUpdateSettings(
        context: Context,
        ids: Set<Int>,
        scope: CoroutineScope,
        onComplete: (Set<Int>) -> Unit = {}
    ) {
        scope.launchSafe(Dispatchers.IO) {
            val deleteJobs = ids.map { id ->
                async {
                    id to deleteFileAndUpdateSettings(context, id)
                }
            }
            val results = deleteJobs.awaitAll()
            // Audit-25 #16: clean the visual cache keys after
            // ALL parallel deletes finished — per-file cleanup
            // raced itself (each delete still saw its siblings)
            // and the header of a fully deleted series, or of a
            // download deleted while active (pruning is skipped
            // while anything is downloading), stayed orphaned.
            val deletedIds = results.filter { it.second }.map { it.first }.toSet()
            if (deletedIds.isNotEmpty()) {
                val children = context.getKeys(DOWNLOAD_EPISODE_CACHE)
                    .mapNotNull { key ->
                        context.getKey<DownloadObjects.DownloadEpisodeCached>(key)
                    }
                // Audit-26 #21: one pass over the children
                // instead of a filter + a children.any() scan
                // per affected parent (quadratic on a bulk
                // delete of a whole library).
                val affectedParents = mutableSetOf<Int>()
                val parentsWithRemainingChild = mutableSetOf<Int>()
                children.forEach { child ->
                    if (child.id in deletedIds) {
                        affectedParents.add(child.parentId)
                        context.removeKey(
                            getFolderName(
                                DOWNLOAD_EPISODE_CACHE,
                                child.parentId.toString()
                            ),
                            child.id.toString()
                        )
                    } else {
                        parentsWithRemainingChild.add(child.parentId)
                    }
                }
                // Movie headers are keyed by the episode id itself.
                (affectedParents + deletedIds).forEach { parentId ->
                    if (parentId !in parentsWithRemainingChild) {
                        context.removeKey(DOWNLOAD_HEADER_CACHE, parentId.toString())
                    }
                }
            }

            val (successfulResults, failedResults) = results.partition { it.second }
            val successfulIds = successfulResults.map { it.first }.toSet()

            if (failedResults.isNotEmpty()) {
                failedResults.forEach { (id, _) ->
                    // TODO show a toast if some failed?
                    Log.e("FileDeletion", "Failed to delete file with ID: $id")
                }
            } else {
                Log.i("FileDeletion", "All files deleted successfully")
            }

            onComplete.invoke(successfulIds)
        }
    }

    private fun deleteFileAndUpdateSettings(context: Context, id: Int): Boolean {
        // Audit-16 #11: stop an in-flight single-subtitle
        // download for this episode first, so it cannot write
        // its file back after the delete below removes it.
        DownloadUtils.cancelSingleSubtitleDownload(id)
        // Audit-26 #86: prove the file is actually deleted
        // BEFORE cancelling the download and dropping its
        // resume registration. The old order cancelled first:
        // when the SAF delete then failed (provider error,
        // locked file), the partial file remained but its
        // resume package, queue entry and info were gone —
        // an orphan the user could neither resume nor delete
        // from the app. deleteFile fires the Stop event only
        // on success, which stops a live instance; the
        // explicit cancel below covers queued/paused entries
        // the event cannot reach (Audit-25 #16), and queue
        // removal is synchronous (Audit-26 #23) so nothing can
        // pop and restart it in between.
        val success = deleteFile(context, id)
        if (success) {
            DownloadQueueManager.cancelDownload(id)
            context.removeKey(KEY_RESUME_PACKAGES, id.toString())
            context.removeKey(KEY_RESUME_IN_QUEUE, id.toString())
            context.removeKey(KEY_DOWNLOAD_INFO, id.toString())
        }
        // Audit-4 #39: never serve a deleted file from the cache.
        fileInfoCache.remove(id)
        return success
    }

    private fun deleteFile(context: Context, id: Int): Boolean {
        val info =
            context.getKey<DownloadedFileInfo>(KEY_DOWNLOAD_INFO, id.toString())
                // Audit-25 #16: no info key means no file was
                // ever created (queued/paused before start);
                // the delete still has to succeed so the
                // caller cleans the cache keys.
                ?: return true
        val file = info.toFile(context)

        // Audit-6 #24: a null handle (the series folder was
        // deleted outside the app, or the SAF tree was revoked)
        // made both comparisons false forever, so the info key
        // could never be removed from inside the app — an orphan
        // entry the user could not delete. An unreachable file is
        // gone as far as the app is concerned.
        // Audit-29 B#20: delete()==false plus ONE transient
        // exists()==false (SAF hiccup) was taken as deleted —
        // info/resume were dropped while the partial stayed on
        // disk as an orphan. Re-check before believing it.
        var isFileDeleted = file == null || file.delete() == true
        if (!isFileDeleted && file != null && file.exists() == false) {
            // Gone only if every re-check agrees.
            isFileDeleted = true
            repeat(3) {
                if (isFileDeleted) {
                    Thread.sleep(300)
                    if (file.exists() != false) isFileDeleted = false
                }
            }
            if (!isFileDeleted) {
                isFileDeleted = file.delete() == true
            }
        }

        if (isFileDeleted) {
            deleteMatchingSubtitles(context, info)
            downloadEvent.invoke(id to DownloadActionType.Stop)
            downloadProgressEvent.invoke(Triple(id, 0, 0))
            downloadStatusEvent.invoke(id to DownloadType.IsStopped)
            // Audit-28 #5: no parked terminal status/progress.
            downloadStatus.remove(id)
            fileInfoCache.remove(id)
            downloadDeleteEvent.invoke(id)
        }

        return isFileDeleted
    }

    fun getDownloadResumePackage(context: Context, id: Int): DownloadResumePackage? {
        return context.getKey<DownloadResumePackage>(KEY_RESUME_PACKAGES, id.toString())
    }

    fun getDownloadQueuePackage(context: Context, id: Int): DownloadQueueWrapper? {
        return context.getKey<DownloadQueueWrapper>(KEY_RESUME_IN_QUEUE, id.toString())
    }

    fun getDownloadEpisodeMetadata(
        episode: ResultEpisode,
        titleName: String,
        apiName: String,
        currentPoster: String?,
        currentIsMovie: Boolean,
        tvType: TvType,
    ): DownloadEpisodeMetadata {
        return DownloadEpisodeMetadata(
            episode.id,
            episode.parentId,
            sanitizeFilename(titleName),
            apiName,
            episode.poster ?: currentPoster,
            episode.name,
            if (currentIsMovie) null else episode.season,
            if (currentIsMovie) null else episode.episode,
            tvType,
        )
    }

    class EpisodeDownloadInstance(
        val context: Context,
        val downloadQueueWrapper: DownloadQueueWrapper
    ) {
        private val TAG = "EpisodeDownloadInstance"
        // Audit-16 #10: @Volatile like the neighbouring
        // state flags — these handles are written on the IO
        // thread and cancelled from the service/UI thread;
        // without a happens-before edge cancelDownload()
        // could read a stale null and leave the subtitle job
        // running past cleanup.
        @Volatile
        private var subtitleDownloadJob: Job? = null
        // Audit-15 #18: a downloadJob field used to sit here —
        // written by both launch sites, read by nothing
        // (cancellation runs through the metadata flags, not
        // the job handle). Removed with its assignments.
        @Volatile
        private var linkLoadingJob: Job? = null

        // Audit-25 #20: pause used to live only in the live
        // DownloadMetaData's event listener. A pause pressed
        // between mirrors (previous metadata closed, next not
        // yet created), during link loading, or before the
        // first metadata existed was lost and the next mirror
        // downloaded anyway. The instance now owns the flag —
        // same pattern as isCancelled (Audit-7 #2) — and the
        // mirror loop waits on it before each attempt.
        @Volatile
        var isPaused = false
            private set

        // Audit-28 #4: set on every Pause; the mirror loop
        // must re-acquire a parallel slot (awaitResumeSlot)
        // before the next attempt, since paused instances do
        // not hold one.
        @Volatile
        private var resumeNeedsSlot = false

        // Audit-27 #10: a duplicate instance that lost the
        // currentDownloads claim never reaches a terminal
        // flag; without this marker it stayed in
        // downloadInstances forever as a zombie holding a
        // concurrency slot. The queue service filters
        // superseded instances out like terminal ones. It
        // must NOT run terminal cleanup: that would remove
        // the real download's resume registration.
        @Volatile
        var isSuperseded = false
            private set

        private val pauseEventListener = { event: Pair<Int, DownloadActionType> ->
            // Audit-27: a Pause/Resume landing after a
            // terminal state must not overwrite Done/Failed
            // status with Paused/Pending.
            if (event.first == downloadQueueWrapper.id &&
                !isCompleted && !isFailed && !isCancelled
            ) {
                when (event.second) {
                    DownloadActionType.Pause -> {
                        isPaused = true
                        resumeNeedsSlot = true
                        // No live metadata may exist to publish
                        // the paused status in the gap.
                        downloadStatus[event.first] = DownloadType.IsPaused
                        downloadStatusEvent.invoke(event.first to DownloadType.IsPaused)
                        // Audit-26 #24: re-emit so the queue
                        // collector re-evaluates slots/FGS with
                        // this instance paused.
                        DownloadQueueManager.forceRefreshQueue()
                    }
                    DownloadActionType.Resume -> {
                        isPaused = false
                        if (downloadStatus[event.first] == DownloadType.IsPaused) {
                            downloadStatus[event.first] = DownloadType.IsPending
                            downloadStatusEvent.invoke(event.first to DownloadType.IsPending)
                        }
                        // Audit-26 #24: the queue service may
                        // have stopped while this was the only
                        // (paused) instance; bring it back.
                        DownloadQueueManager.ensureQueueService(context)
                        DownloadQueueManager.forceRefreshQueue()
                    }
                    DownloadActionType.Stop -> isPaused = false
                }
            }
        }

        init {
            downloadEvent += pauseEventListener
        }

        private fun removePauseListener() {
            downloadEvent -= pauseEventListener
        }

        private suspend fun waitIfPaused() {
            while (isPaused && !isCancelled) {
                delay(100)
            }
        }

        /** isCompleted just means the download should not be retried.
         * It includes stopped by user AND completion of file download.
         * */
        // Audit-14 #11: written from service/UI threads, read
        // from IO coroutines — without @Volatile the reader can
        // spin on a stale value (same class as Audit-13 #6).
        // Audit-26 #23: terminal transitions (completed /
        // cancelled / failed) are claimed under one lock. The
        // old check-then-set on @Volatile fields let two
        // threads (notification Stop + download loop failure)
        // both see the old false and both run cleanup — double
        // Stop events, double subtitle deletion, status
        // overwritten by whichever cleanup ran last. The lock
        // is reentrant, so cleanup re-entering cancelDownload
        // on the same thread (service Stop listener) is safe.
        private val terminalStateLock = Any()

        @Volatile
        var isCompleted = false
            set(value) {
                val claimed = synchronized(terminalStateLock) {
                    // Audit-27: first terminal transition wins,
                    // atomically — the old check-then-set let
                    // completed+cancelled (or failed+cancelled)
                    // both land, running two cleanups.
                    if (!value || field || isFailed || isCancelled) {
                        false
                    } else {
                        field = value
                        true
                    }
                }
                if (claimed) {
                    if (value) {
                        removePauseListener()
                        removeKey(KEY_RESUME_IN_QUEUE, downloadQueueWrapper.id.toString())
                        // Audit-28 #5: no stale terminal state —
                        // resume package, status entry and cached
                        // file info all go; later binds derive
                        // Done from the stored completion marker.
                        removeKey(KEY_RESUME_PACKAGES, downloadQueueWrapper.id.toString())
                        downloadStatus.remove(downloadQueueWrapper.id)
                        fileInfoCache.remove(downloadQueueWrapper.id)
                        // Do not emit events when completed as it may also trigger on cancellation.


                        // Force refresh the queue when completed.
                        // May lead to some redundant calls, but ensures that the queue is always up to date.
                        DownloadQueueManager.forceRefreshQueue()
                    }
                }
            }

        /** Cancels all active jobs and sets instance to failed. */
        fun cancelDownload() {
            // Audit-26 #23: a Stop landing after completion or
            // failure must not run the stopped cleanup over the
            // terminal state (it deleted the finished
            // download's subtitles and overwrote Done/Failed
            // with Stopped). Already-cancelled is a no-op too.
            // Audit-27: claim the terminal state inside the
            // lock BEFORE cancelling jobs — checking outside
            // let completion land in between, after which
            // isCancelled=true ran the stopped cleanup over
            // the finished download.
            synchronized(terminalStateLock) {
                if (isCompleted || isFailed || isCancelled) return
                isCancelled = true
            }
            val cause = "Cancel call from cancelDownload"
            this.subtitleDownloadJob?.cancel(cause)
            this.linkLoadingJob?.cancel(cause)
            // Should not cancel the download job, it may need to clean up itself.
            // Better to send a status event using isStopped and let it cancel itself.
        }

        // Run to cancel ongoing work, delete partial work and refresh queue
        private fun cleanup(status: DownloadType) {
            removePauseListener()
            removeKey(KEY_RESUME_IN_QUEUE, downloadQueueWrapper.id.toString())
            val id = downloadQueueWrapper.id

            // Delete subtitles on cancel — Audit-7 #4: ONLY on
            // cancel. This cleanup also runs for failures (via
            // the isFailed setter), and a failed video used to
            // take its already-downloaded subtitles with it; the
            // resume path has no subtitle job, so they were never
            // fetched again and the finished download silently
            // had no subtitles.
            if (status == DownloadType.IsStopped) {
                safe {
                    val info = context.getKey<DownloadedFileInfo>(KEY_DOWNLOAD_INFO, id.toString())
                    if (info != null) {
                        deleteMatchingSubtitles(context, info)
                    }
                }
            }

            // Audit-28 #5: terminal cleanup owns the stale
            // state instead of relying on the queue service
            // listener being alive. Stopped discards the resume
            // package (its partial is deleted by the loop) and
            // zeroes progress; Failed keeps the package for
            // manual resume. The status entry is removed, not
            // parked forever: it blocked the file-info cache
            // and painted Failed/Stopped on every later bind
            // even after a re-download was queued. Live views
            // still get the terminal event below.
            if (status == DownloadType.IsStopped) {
                removeKey(KEY_RESUME_PACKAGES, id.toString())
                downloadProgressEvent.invoke(Triple(id, 0, 0))
            }
            fileInfoCache.remove(id)
            downloadStatusEvent.invoke(Pair(id, status))
            downloadStatus.remove(id)
            // Audit-8 #3: the Stop event means "the user stopped
            // this" to its only listener (DownloadQueueService),
            // which reacts by cancelling the instance and
            // clearing its resume keys. Firing it for FAILURES
            // made the service convert every failure into a user
            // stop: a second cleanup ran as IsStopped, deleting
            // the subtitles Audit-7 #4 preserves for failures,
            // overwriting the shown status Failed -> Stopped, and
            // discarding the resume package (mirror progress)
            // that the failure path deliberately keeps.
            if (status == DownloadType.IsStopped) {
                downloadEvent.invoke(Pair(id, DownloadActionType.Stop))
            }

            // Force refresh the queue when failed.
            // May lead to some redundant calls, but ensures that the queue is always up to date.
            DownloadQueueManager.forceRefreshQueue()
        }

        @Volatile
        var isCancelled = false
            set(value) {
                val claimed = synchronized(terminalStateLock) {
                    // Audit-27: first terminal transition wins.
                    if (!value || field || isCompleted || isFailed) {
                        false
                    } else {
                        field = value
                        true
                    }
                }
                if (claimed) cleanup(DownloadType.IsStopped)
            }


        /** This failure can be both downloader and user initiated.
         * Do not automatically retry in case of failure. */
        @Volatile
        var isFailed = false
            set(value) {
                val claimed = synchronized(terminalStateLock) {
                    // Audit-27: first terminal transition wins.
                    // This also makes the finally-block
                    // check-then-act (isFailed = !completed &&
                    // !cancelled) harmless when a cancel lands
                    // between the check and the set.
                    if (!value || field || isCompleted || isCancelled) {
                        false
                    } else {
                        field = value
                        true
                    }
                }
                if (claimed) cleanup(DownloadType.IsFailed)
            }

        companion object {
            private fun displayNotification(context: Context, id: Int, notification: Notification) {
                safe {
                    // Audit-23 #11: see DownloadQueueService —
                    // the permission does not exist below API 33.
                    if (SDK_INT >= 33 &&
                        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED
                    ) return@safe

                    NotificationManagerCompat.from(context)
                        .notify(DOWNLOAD_NOTIFICATION_TAG, id, notification)
                }
            }
        }

        private suspend fun downloadFromResume(
            downloadResumePackage: DownloadResumePackage,
            notificationCallback: (Int, Notification) -> Unit,
        ) {
            val item = downloadResumePackage.item
            val id = item.ep.id
            // Audit-13 #1: claim the id atomically — the old
            // contains-check and the add were two separate
            // operations, so two starts of the same episode
            // racing each other (queue relaunch + manual
            // resume) both passed the check and downloaded
            // the same file concurrently, corrupting it.
            // StateFlow.update retries its lambda under
            // contention with the newest value, so seeing the
            // id inside the lambda means another start owns
            // it. (Same claim pattern as popQueue, Audit-4 #2.)
            var alreadyDownloading = false
            _currentDownloads.update { downloads ->
                // Audit-14 #5: reassign the flag on EVERY
                // invocation of the transform. update() retries
                // under contention, and the previous shape only
                // ever set the flag to true — a failed attempt
                // that saw the id (owner still downloading)
                // followed by a winning retry on the emptied set
                // (owner just finished) added the id but left
                // the flag true, so the caller returned via the
                // Resume path without ever entering the
                // try/finally that removes the id: the episode
                // stayed claimed forever with nothing running.
                alreadyDownloading = downloads.contains(id)
                if (alreadyDownloading) {
                    downloads
                } else {
                    downloads + id
                }
            }
            // Audit-29 #B2: set when the scope itself is
            // cancelled (service teardown, system kill of the
            // coroutine) so the finally below does not record
            // it as a user-visible failure.
            var systemCancelled = false
            if (alreadyDownloading) { // IF IT IS ALREADY DOWNLOADING, RESUME IT
                // Audit-25 #20: this duplicate instance never
                // reaches a terminal flag; drop its pause
                // listener instead of leaking it.
                // Audit-27 #10: mark superseded so the queue
                // service filters it out instead of letting
                // it hold a slot as a zombie.
                isSuperseded = true
                removePauseListener()
                DownloadQueueManager.forceRefreshQueue()
                downloadEvent.invoke(id to DownloadActionType.Resume)
                return
            }

            try {
                // Audit-29 B#21: a corrupt persisted linkIndex
                // (negative / past the end after links shrank)
                // crashed on links[-1] or ran zero mirrors and
                // failed — with the package kept, every restart
                // repeated it. Clamp into range; an empty link
                // list can never succeed, so drop the package.
                if (item.links.isEmpty()) {
                    context.removeKey(KEY_RESUME_PACKAGES, id.toString())
                    isFailed = true
                    return
                }
                val startIndex = (downloadResumePackage.linkIndex ?: 0)
                    .coerceIn(0, item.links.lastIndex)
                for (index in startIndex until item.links.size) {
                    // Audit-7 #2: a user stop is delivered as an
                    // event that only a live DownloadMetaData hears.
                    // A stop landing before the first metadata
                    // exists, or between mirrors (previous metadata
                    // closed, next not yet created), was lost and
                    // the loop downloaded the episode anyway. The
                    // persisted isCancelled flag is checked here so
                    // the stop survives those gaps.
                    if (isCancelled) break
                    val link = item.links[index]
                    var attemptResume = startIndex == index
                    var sameMirrorRetriesLeft = 1
                    var connectionResult: DownloadStatus

                    // Audit-28 #4: a paused attempt released its
                    // sockets and kept the partial; loop here
                    // (without consuming the retrySame budget)
                    // until Resume, re-acquiring a parallel slot
                    // first, then retry the SAME mirror through
                    // the resume path — which restarts from zero
                    // when the server cannot Range or the content
                    // changed, never appending onto the partial.
                    while (true) {
                        // Audit-25 #20: honour a pause pressed in
                        // the gap before this mirror starts.
                        waitIfPaused()
                        if (isCancelled) {
                            connectionResult = DOWNLOAD_STOPPED
                            break
                        }
                        if (resumeNeedsSlot) {
                            val granted = awaitResumeSlot(
                                context,
                                id,
                                isPaused = { isPaused },
                                isCancelled = { isCancelled }
                            )
                            if (!granted) continue
                            resumeNeedsSlot = false
                        }

                        setKey(
                            KEY_RESUME_PACKAGES,
                            id.toString(),
                            DownloadResumePackage(item, index)
                        )

                        connectionResult =
                            downloadSingleEpisode(
                                context,
                                item.source,
                                item.folder,
                                item.ep,
                                link,
                                notificationCallback,
                                attemptResume
                            )

                        if (connectionResult.paused) {
                            attemptResume = true
                            resumeNeedsSlot = true
                            if (isPaused) {
                                downloadStatus[id] = DownloadType.IsPaused
                                downloadStatusEvent.invoke(
                                    id to DownloadType.IsPaused
                                )
                            }
                            continue
                        }
                        if (connectionResult.retrySame &&
                            sameMirrorRetriesLeft > 0
                        ) {
                            sameMirrorRetriesLeft--
                            attemptResume = true
                            continue
                        }
                        break
                    }
                    if (isCancelled) break

                    // Audit-7 #2: a stop that landed while this
                    // mirror was being attempted ends the loop
                    // quietly — it is neither success nor failure.
                    if (isCancelled) break

                    // Audit-21 #4: DOWNLOAD_STOPPED also arrives
                    // WITHOUT an instance stop — the file watcher
                    // (or the post-join missing-file check) stops
                    // the metadata when the partial file is
                    // deleted outside the app. Its success=true
                    // only means "do not retry / try the next
                    // mirror"; mapping it to isCompleted recorded
                    // a vanished file as a finished download and
                    // discarded the resume package. Adopt it as
                    // an instance stop instead, so cleanup runs
                    // the stopped path.
                    if (connectionResult.stopped) {
                        isCancelled = true
                        break
                    }

                    if (connectionResult.success) { // SUCCESS
                        isCompleted = true
                        break
                    } else if (!connectionResult.tryNext || index >= item.links.lastIndex) {
                        isFailed = true
                        break
                    }
                }
            } catch (e: CancellationException) {
                // Audit-14 #10: not a failure.
                // Audit-29 #B2: but the finally below still
                // ran isFailed = true, whose cleanup painted
                // Failed, removed the resume-in-queue
                // registration (so a restart never resumed
                // it) and dropped the pause listener — a
                // system cancellation became a permanent
                // failure. The resume package and queue
                // registration stay for the next start.
                systemCancelled = true
                throw e
            } catch (e: Exception) {
                isFailed = true
                logError(e)
            } finally {
                // Audit-7 #2: a user stop already ran its own
                // cleanup via the isCancelled setter; do not
                // re-report it as a failure here.
                if (!systemCancelled) {
                    isFailed = !isCompleted && !isCancelled
                }
                // Audit-3 #32: a completed download no longer needs
                // its resume package; leaving it behind accumulated
                // one stale entry per finished download forever.
                if (isCompleted) {
                    context.removeKey(KEY_RESUME_PACKAGES, id.toString())
                }
                _currentDownloads.update { downloads ->
                    downloads - id
                }
            }
        }

        private suspend fun startDownload(
            info: DownloadItem?,
            pkg: DownloadResumePackage?
        ) {
            try {
                if (info != null) {
                    // Audit-29 B#21: returning without a terminal
                    // flag left the instance holding its queue
                    // slot as a zombie.
                    if (info.links.isEmpty()) {
                        isFailed = true
                        return
                    }
                    // Audit-29 #B3: fresh links were ignored
                    // whenever a resume package existed — the
                    // stored package's signed URLs, however
                    // old/expired, were retried forever, and
                    // re-downloading from the episode page
                    // (which regenerates links) could never
                    // replace them. The fresh link list wins;
                    // only the resume position carries over,
                    // matched to the same mirror by identity
                    // (source/name/quality/type — the URL is
                    // exactly what went stale). No match means
                    // the first fresh mirror resumes the
                    // partial, which the HLS fingerprint /
                    // plain validator checks still guard.
                    val oldPackage =
                        getDownloadResumePackage(context, info.ep.id)
                    val oldLink = oldPackage?.let { dpkg ->
                        dpkg.item.links.getOrNull(dpkg.linkIndex ?: 0)
                    }
                    val resumeIndex = oldLink?.let { old ->
                        info.links.indexOfFirst { fresh ->
                            fresh.source == old.source &&
                                fresh.name == old.name &&
                                fresh.quality == old.quality &&
                                fresh.type == old.type
                        }.takeIf { it >= 0 }
                    } ?: if (oldPackage != null) 0 else null
                    downloadFromResume(
                        DownloadResumePackage(info, resumeIndex)
                    ) { id, notification ->
                        displayNotification(context, id, notification)
                    }
                } else if (pkg != null) {
                    downloadFromResume(pkg) { id, notification ->
                        displayNotification(context, id, notification)
                    }
                }
                return
            } catch (e: CancellationException) {
                // Audit-14 #10: not a failure.
                throw e
            } catch (e: Exception) {
                isFailed = true
                logError(e)
                return
            }
        }

        private suspend fun downloadFromResume() {
            val resumePackage = downloadQueueWrapper.resumePackage ?: return
            downloadFromResume(resumePackage) { id, notification ->
                displayNotification(context, id, notification)
            }
        }

        fun startDownload() {
            // Audit-27 #10: a cancel landing between
            // registration and start must not be undone by
            // re-writing the resume-in-queue key cleanup
            // just removed.
            if (isCancelled || isSuperseded) return
            Log.d(TAG, "Starting download ${downloadQueueWrapper.id}")
            setKey(KEY_RESUME_IN_QUEUE, downloadQueueWrapper.id.toString(), downloadQueueWrapper)

            ioSafe {
                if (downloadQueueWrapper.resumePackage != null) {
                    downloadFromResume()
                    // Load links if they are not already loaded
                } else if (downloadQueueWrapper.downloadItem != null && downloadQueueWrapper.downloadItem.links.isNullOrEmpty()) {
                    downloadEpisodeWithoutLinks()
                } else if (downloadQueueWrapper.downloadItem?.links != null) {
                    downloadEpisodeWithLinks(
                        sortedLinksForDownload(
                            downloadQueueWrapper.downloadItem.links
                        ),
                        downloadQueueWrapper.downloadItem.subs
                    )
                } else {
                    // Audit-30 B3: both-null wrapper — fail
                    // terminally instead of holding the slot.
                    isFailed = true
                }
            }
        }

        // Slim #23: order mirrors by quality only (the download
        // quality profile is gone), shared by the provided-links
        // and loaded-links paths. HLS variant selection inside a
        // master playlist honours link.quality in
        // M3u8Helper.hslLazy.
        private fun sortedLinksForDownload(
            links: Collection<ExtractorLink>
        ): List<ExtractorLink> {
            return links.sortedBy { link ->
                // Negative, because the highest priority should be first
                -getLinkPriority(link)
            }
        }

        private fun downloadEpisodeWithLinks(
            links: List<ExtractorLink>,
            subs: List<SubtitleData>?
        ) {
            val downloadItem = downloadQueueWrapper.downloadItem ?: return
            // Audit-25 #16: a delete/stop landing before this
            // entry must not write the header/episode cache
            // keys back after the delete cleaned them.
            if (isCancelled) return
            try {
                // Prepare visual keys
                setKey(
                    DOWNLOAD_HEADER_CACHE,
                    downloadItem.resultId.toString(),
                    DownloadObjects.DownloadHeaderCached(
                        apiName = downloadItem.apiName,
                        url = downloadItem.resultUrl,
                        type = downloadItem.resultType,
                        name = downloadItem.resultName,
                        poster = downloadItem.resultPoster,
                        id = downloadItem.resultId,
                        cacheTime = System.currentTimeMillis(),
                    )
                )
                setKey(
                    getFolderName(
                        DOWNLOAD_EPISODE_CACHE,
                        downloadItem.resultId.toString()
                    ), // 3 deep folder for faster access
                    downloadItem.episode.id.toString(),
                    DownloadObjects.DownloadEpisodeCached(
                        name = downloadItem.episode.name,
                        poster = downloadItem.episode.poster,
                        episode = downloadItem.episode.episode,
                        season = downloadItem.episode.season,
                        id = downloadItem.episode.id,
                        parentId = downloadItem.resultId,
                        score = downloadItem.episode.score,
                        description = downloadItem.episode.description,
                        cacheTime = System.currentTimeMillis(),
                    )
                )

                val meta =
                    getDownloadEpisodeMetadata(
                        downloadItem.episode,
                        downloadItem.resultName,
                        downloadItem.apiName,
                        downloadItem.resultPoster,
                        downloadItem.isMovie,
                        downloadItem.resultType
                    )

                // Audit-28 #2: stable parent id, not the title
                // (meta.parentId matches the single-subtitle
                // path in DownloadUtils).
                val folder =
                    getFolder(downloadItem.resultType, meta.parentId)
                val src = "$DOWNLOAD_NAVIGATE_TO/${downloadItem.resultId}"

                // DOWNLOAD VIDEO
                val info = DownloadItem(src, folder, meta, links)

                ioSafe {
                    startDownload(info, null)
                }

                // 1. Checks if the lang should be downloaded
                // 2. Makes it into the download format
                // 3. Downloads it as a .vtt file
                // Audit-25 #18: registered by episode id so a
                // delete can cancel it even after this instance
                // left downloadInstances (video done, subtitle
                // still running).
                this.subtitleDownloadJob =
                    DownloadUtils.launchRegisteredSubtitleJob(downloadItem.episode.id) {
                    // Audit-19 #12: a stop pressed during setup
                    // can run before this job's handle was
                    // visible to cancelDownload(), and nothing
                    // here checked the flag — the job downloaded
                    // subtitles back after the stop cleanup had
                    // deleted them. Bail out on the flag, at
                    // entry and before each file.
                    if (isCancelled) return@launchRegisteredSubtitleJob
                    run {
                        val downloadList = SubtitlesFragment.getDownloadSubsLanguageTagIETF()

                        subs?.filter { subtitle ->
                            // Audit-29 B#22: case-sensitive tag and
                            // name matching missed "EN"/"ENGLISH"
                            // subtitles the user asked for.
                            downloadList.any { langTagIETF ->
                                subtitle.languageCode?.equals(langTagIETF, true) == true ||
                                        subtitle.languageCode
                                            ?.substringBefore('-')
                                            ?.equals(
                                                langTagIETF.substringBefore('-'),
                                                true
                                            ) == true ||
                                        subtitle.originalName.contains(
                                            fromTagToEnglishLanguageName(
                                                langTagIETF
                                            ) ?: langTagIETF,
                                            ignoreCase = true
                                        )
                            }
                        }
                            ?.map { ExtractorSubtitleLink(it.name, it.url, "", it.headers) }
                            // Audit-29 B#22: dedupe before the cap —
                            // duplicate entries burned the 3 slots
                            // and re-downloaded the same file.
                            ?.distinctBy { it.name.lowercase() to it.url }
                            ?.take(3) // max subtitles download hardcoded (?_?)
                            ?.forEach { link ->
                                if (isCancelled) return@run
                                val fileName = getFileName(context, meta)
                                downloadSubtitle(context, link, fileName, folder)
                            }
                    // Audit-25 #18: no catch-delete here. On
                    // cancellation this used to delete ALL
                    // matching subtitles — including previously
                    // good ones the new download never replaced.
                    // Stop/delete cleanup already owns removing
                    // subtitles when that is the intent.
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Audit-14 #13: the old guard only marked failure
                // when the job handle was still null, but this code
                // always runs INSIDE the launched job, so the
                // guard never fired — a setup exception (setKey,
                // getFolder) left the queue entry hanging forever
                // instead of failed. Any exception here is a
                // failure of this entry.
                isFailed = true
                logError(e)
            }
        }

        // Audit-17 #2: exception safety net, mirroring the
        // sibling paths — the tail of this function (profile
        // priority sort, subtitle sort) had none, so a setup
        // exception escaped into the detached launcher and
        // the instance never got a terminal flag: a zombie
        // holding a queue slot for the process lifetime.
        private suspend fun downloadEpisodeWithoutLinks() {
            try {
                downloadEpisodeWithoutLinksInner()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                isFailed = true
                logError(e)
            }
        }

        private suspend fun downloadEpisodeWithoutLinksInner() {
            val downloadItem = downloadQueueWrapper.downloadItem ?: return

            val generator = RepoLinkGenerator(listOf(downloadItem.episode))
            // Audit-13 #16: synchronized sets — generateLinks
            // fans its callbacks out in parallel, and a plain
            // HashSet can silently lose entries when concurrent
            // adds collide during a resize (a mirror or a
            // subtitle vanishing, or a false "no links").
            val currentLinks =
                java.util.Collections.synchronizedSet(mutableSetOf<ExtractorLink>())
            val currentSubs =
                java.util.Collections.synchronizedSet(mutableSetOf<SubtitleData>())
            val meta =
                getDownloadEpisodeMetadata(
                    downloadItem.episode,
                    downloadItem.resultName,
                    downloadItem.apiName,
                    downloadItem.resultPoster,
                    downloadItem.isMovie,
                    downloadItem.resultType
                )

            createDownloadNotification(
                context,
                downloadItem.apiName,
                txt(R.string.loading).asString(context),
                meta,
                DownloadType.IsPending,
                0,
                1,
                { _, _ -> },
                null,
                null,
                0
            )?.let { linkLoadingNotification ->
                displayNotification(context, downloadItem.episode.id, linkLoadingNotification)
            }

            linkLoadingJob = ioSafe {
                generator.generateLinks(
                    offset = 0,
                    clearCache = false,
                    sourceTypes = LOADTYPE_INAPP_DOWNLOAD,
                    callback = {
                        it.first?.let { link ->
                            currentLinks.add(link)
                        }
                    },
                    subtitleCallback = { sub ->
                        currentSubs.add(sub)
                    })
            }

            // Wait for link loading completion
            linkLoadingJob?.join()

            // Remove link loading notification
            NotificationManagerCompat.from(context)
                .cancel(DOWNLOAD_NOTIFICATION_TAG, downloadItem.episode.id)

            // Audit-13 #7: also honour THIS instance's flag —
            // a stop landing before linkLoadingJob was assigned
            // cancelled a still-null field and only set
            // isCancelled; checking just the job let the flow
            // continue into downloadEpisodeWithLinks, writing
            // subtitle files and toasting "download started"
            // for a download the user had already stopped.
            if (isCancelled || linkLoadingJob?.isCancelled == true) {
                // Same as if no links, but no toast.
                // Cancelled link loading is presumed to be user initiated
                isCancelled = true
                return
            } else if (currentLinks.isEmpty()) {
                main {
                    showToast(
                        R.string.no_links_found_toast,
                        Toast.LENGTH_SHORT
                    )
                }
                isFailed = true
                return
            } else {
                main {
                    showToast(
                        R.string.download_started,
                        Toast.LENGTH_SHORT
                    )
                }
            }

            val sortedLinks = sortedLinksForDownload(currentLinks)

            downloadEpisodeWithLinks(
                sortedLinks,
                sortSubs(currentSubs),
            )
        }
    }
}
