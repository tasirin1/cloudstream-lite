package com.lagradost.cloudstream3.utils.downloader

import android.content.Context
import android.util.Log
import androidx.core.content.ContextCompat
import android.widget.Toast
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKeys
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.services.DownloadQueueService
import com.lagradost.cloudstream3.services.DownloadQueueService.Companion.downloadInstances
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.DOWNLOAD_EPISODE_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DataStore.getFolderName
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadQueueWrapper
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.KEY_RESUME_IN_QUEUE
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.downloadStatus
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.downloadStatusEvent
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.getDownloadFileInfo
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.getDownloadQueuePackage
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.getDownloadResumePackage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// 1. Put a download on the queue
// 2. The queue manager starts a foreground service to handle the queue
// 3. The service pops items into EpisodeDownloadInstances
//    (Audit-26 #88: no WorkManager involved anymore).
object DownloadQueueManager {
    private const val TAG = "DownloadQueueManager"
    const val QUEUE_KEY = "download_queue_key"

    // Fork fix (audit #22): init() may run again when MainActivity is
    // recreated; the persistence collector must only ever start once.
    private val queuePersistenceStarted =
        java.util.concurrent.atomic.AtomicBoolean(false)

    // Audit-26 #6: init() is called from MainActivity AND from
    // DownloadQueueService (onCreate + the onStartCommand
    // revive path), and each call launched its own merge. Two
    // merges racing read the same pre-resume ids, both removed
    // the resume keys, and both started the service — the
    // distinctBy hid the duplicate queue entries but not the
    // key-removal race against a download starting in between.
    // Serialize the merges; a queued second init simply finds
    // nothing left to merge.
    private val initMutex = Mutex()

    // Audit-27 #10: one lock serializing every queue-state
    // transition against pop+register. Popping removed the
    // wrapper from the queue before the service registered
    // the instance in downloadInstances; in that gap add()
    // saw the episode neither queued nor downloading and
    // queued a duplicate (which later hit the
    // alreadyDownloading early return and sat as a zombie
    // holding a slot), and cancelDownload() found no
    // instance and removed nothing from the queue, so the
    // cancel was lost and the download started anyway.
    // Java monitors are reentrant, so helpers may nest.
    private val queueStateLock = Any()

    /** Flow of all active queued download, no active downloads.
     * This flow may see many changes, do not place expensive observers.
     * downloadInstances is the flow keeping track of active downloads.
     * @see com.lagradost.cloudstream3.services.DownloadQueueService.Companion.downloadInstances
     */
    private val _queue: MutableStateFlow<Array<DownloadQueueWrapper>> by lazy {
        /** Persistent queue */
        val currentValue = getKey<Array<DownloadQueueWrapper>>(QUEUE_KEY) ?: emptyArray()
        // Audit-29 B#26: drop corrupt both-null wrappers instead
        // of letting them reach the collector as id-0 zombies.
        MutableStateFlow(
            currentValue.filter {
                it.resumePackage != null || it.downloadItem != null
            }.toTypedArray()
        )
    }

    val queue: StateFlow<Array<DownloadQueueWrapper>> by lazy { _queue }

    /** Start the queue, marks all queue objects as in progress.
     * Note that this may run twice without the service restarting
     * because MainActivity may be recreated. */
    fun init(context: Context) {
        if (queuePersistenceStarted.compareAndSet(false, true)) {
            ioSafe {
                // Audit-26 #20: every emission re-serialized the
                // whole queue (links, headers and all) into
                // SharedPreferences — including forceRefreshQueue
                // copyOf() emissions with identical contents,
                // which fire on every completion/failure/cancel.
                // Persist only on a real content change; the
                // initial emission still writes once, which also
                // normalizes a legacy stored queue.
                _queue
                    .distinctUntilChanged { old, new ->
                        old.contentEquals(new)
                    }
                    .collect { queue ->
                        setKey(QUEUE_KEY, queue)
                    }
            }
        }

        ioSafe startQueue@{
            initMutex.withLock {
            // Do not automatically start the queue if safe mode is activated.
            if (PluginManager.isSafeMode()) {
                // Prevent misleading UI
                VideoDownloadManager.cancelAllDownloadNotifications(context)
                return@startQueue
            }

            val preResumeIds = getPreResumeIds()
            // Audit-27 #10: filter+merge under queueStateLock,
            // so a pop+register cannot slip between the
            // isCurrentlyDownloading filter and the merge and
            // get merged back in as a duplicate.
            val (resumeQueue, newQueue) = synchronized(queueStateLock) {
            val resumeQueue =
                preResumeIds.filterNot {
                    VideoDownloadManager.currentDownloads.value.contains(it)
                }
                    .mapNotNull { id ->
                        getDownloadResumePackage(context, id)?.toWrapper()
                            ?: getDownloadQueuePackage(context, id)
                    }
                    // Audit-30 B3: a corrupt both-null wrapper
                    // merged from the resume store popped into
                    // an instance that started nothing and
                    // never reached a terminal flag — a zombie
                    // holding a concurrency slot (the queue
                    // loader already filters these, Audit-29
                    // B#26; this merge path did not).
                    .filter {
                        it.resumePackage != null || it.downloadItem != null
                    }
                    // Audit-15 #2: also skip wrappers whose
                    // episode already has a live instance —
                    // currentDownloads only covers downloads
                    // past the claim, so an episode still in
                    // its link-loading phase was merged back
                    // in as a duplicate. When popped, the
                    // duplicate hit the alreadyDownloading
                    // early return without ever setting a
                    // terminal flag: a zombie holding a
                    // concurrency slot forever. add() below
                    // already guards with the same check.
                    .filterNot { it.isCurrentlyDownloading() }

            val newQueue = _queue.updateAndGet { localQueue ->
                // Add resume packages to the first part of the queue, since they may have been removed from the queue when they started
                (resumeQueue + localQueue).distinctBy { it.id }.toTypedArray()
            }
            resumeQueue to newQueue
            }

            // Once added to the queue they can be safely removed.
            // Audit-7 #21: remove only the ids that were actually
            // read and merged — wiping the WHOLE folder raced
            // with a download starting in the meantime, whose
            // freshly written resume key vanished with the rest.
            // Audit-11 #1: this loop used to remove ALL
            // pre-resume ids anyway — including downloads that
            // are RUNNING right now (filtered out of the merge
            // above precisely because they are running). Their
            // key is their only auto-resume registration: with
            // it gone, a process death before completion lost
            // the download forever. Remove only merged ids.
            resumeQueue.forEach { wrapper ->
                removeKey(KEY_RESUME_IN_QUEUE, wrapper.id.toString())
            }

            // Make sure the download buttons display a pending status
            // Audit-30 B5: a queued twin of an ACTIVE download
            // (legacy/restored queue) repainted it IsPending,
            // hiding the live progress state.
            newQueue.forEach { obj ->
                if (!obj.isCurrentlyDownloading()) {
                    setQueueStatus(obj.id, VideoDownloadManager.DownloadType.IsPending)
                }
            }

            if (newQueue.any()) {
                startQueueService(context)
            }
            }
        }
    }

    /** Downloads not yet started or in progress. */
    private fun getPreResumeIds(): Set<Int> {
        return getKeys(KEY_RESUME_IN_QUEUE)?.mapNotNull {
            it.substringAfter("$KEY_RESUME_IN_QUEUE/").toIntOrNull()
        }?.toSet()
            ?: emptySet()
    }

    /** Adds an object to the internal persistent queue. It does not re-add an existing item. @return true if successfully added  */
    private fun add(downloadQueueWrapper: DownloadQueueWrapper): Boolean {
        // Audit-26 #26: the wrapper's toString includes every
        // mirror link with its headers — Cookie/Authorization
        // and signed URLs landed in logcat. Log the id only.
        Log.d(TAG, "Download added to queue: ${downloadQueueWrapper.id}")
        // Audit-27 #10: check+enqueue atomic vs pop+register.
        // Audit-30 B5: reassign on every CAS retry (see
        // popQueue). Returning true for a queued twin of an
        // ACTIVE download made addToQueue repaint it
        // IsPending over the live IsDownloading status.
        var accepted = false
        synchronized(queueStateLock) {
            _queue.updateAndGet { localQueue ->
            // Do not add the same episode twice
            if (downloadQueueWrapper.isCurrentlyDownloading()) {
                accepted = false
                return@updateAndGet localQueue
            }
            accepted = true
            if (localQueue.any { it.id == downloadQueueWrapper.id }) {
                return@updateAndGet localQueue
            }
            localQueue + downloadQueueWrapper
            }
        }
        return accepted
    }

    /** Removes all objects with the same id from the internal persistent queue */
    private fun remove(id: Int) {
        Log.d(TAG, "Download removed from the queue: $id")
        synchronized(queueStateLock) {
        _queue.update { localQueue ->
            // The check is to prevent unnecessary updates
            if (!localQueue.any { it.id == id }) {
                return@update localQueue
            }

            localQueue.filter { it.id != id }.toTypedArray()
        }
        }
    }

    /** Removes all items and returns the previous queue */
    private fun removeAll(): Array<DownloadQueueWrapper> {
        Log.d(TAG, "Removed everything from queue")
        return synchronized(queueStateLock) {
            _queue.getAndUpdate {
                emptyArray()
            }
        }
    }

    private fun reorder(downloadQueueWrapper: DownloadQueueWrapper, newPosition: Int) {
        // Audit-23 #32: reorder used to INSERT the passed wrapper
        // when it was no longer queued. A drag racing a pop,
        // cancel, or completion therefore resurrected an active
        // or cancelled download as a duplicate queue entry.
        // Only move the instance still present in the queue.
        synchronized(queueStateLock) {
        if (downloadQueueWrapper.isCurrentlyDownloading()) return
        _queue.update { localQueue ->
            val existing = localQueue.firstOrNull { it.id == downloadQueueWrapper.id }
                ?: return@update localQueue
            val remaining = localQueue.filter { it.id != existing.id }.toMutableList()
            val newIndex = newPosition.coerceIn(0, remaining.size)
            remaining.add(newIndex, existing)
            remaining.toTypedArray()
        }
        }
    }

    /** Start a real download from the first item in the queue.
     * Audit-27 #10: [register] runs inside queueStateLock,
     * before popQueue returns, so no add/cancel can observe
     * the episode neither queued nor registered. */
    fun popQueue(
        context: Context,
        register: (VideoDownloadManager.EpisodeDownloadInstance) -> Unit = {},
    ): VideoDownloadManager.EpisodeDownloadInstance? = synchronized(queueStateLock) {
        // Audit-4 #2: claim the first item atomically. The old
        // read-then-remove let two queue collectors both read the
        // same first item before either removed it, starting the
        // same episode twice. The lambda only records which item
        // the winning update removed, so a CAS retry stays
        // consistent (a failed attempt re-reads the same queue).
        var claimed: DownloadQueueWrapper? = null
        _queue.getAndUpdate { localQueue ->
            // Audit-15 #1: reset per invocation — the same
            // stale-claim bug as Audit-14 #5 survived here.
            // A CAS retry that observes an empty queue (the
            // item was removed concurrently) must not keep
            // the previous attempt's claim, or popQueue
            // starts a download the user just deleted.
            claimed = null
            val first = localQueue.firstOrNull() ?: return@getAndUpdate localQueue
            claimed = first
            localQueue.filter { it.id != first.id }.toTypedArray()
        }
        val first = claimed ?: return@synchronized null

        Log.d(TAG, "Download removed from the queue: ${first.id}")

        val downloadInstance = VideoDownloadManager.EpisodeDownloadInstance(context, first)
        register(downloadInstance)
        downloadInstance
    }

    /** Marks the item as in queue for the download button */
    private fun setQueueStatus(id: Int, status: VideoDownloadManager.DownloadType) {
        downloadStatusEvent.invoke(
            Pair(
                id,
                status
            )
        )
        // Audit-28 #5: terminal statuses are events, not
        // parked state — a leftover IsStopped entry blocked
        // the file-info cache and repainted Stopped on later
        // binds. Pending is live state and stays.
        if (status == VideoDownloadManager.DownloadType.IsStopped ||
            status == VideoDownloadManager.DownloadType.IsFailed ||
            status == VideoDownloadManager.DownloadType.IsDone
        ) {
            downloadStatus.remove(id)
        } else {
            downloadStatus[id] = status
        }
    }

    /** Audit-26 #24: a resumed download whose queue service
     * already stopped (it was the only, paused, instance)
     * needs the service back for slot management/FGS. */
    fun ensureQueueService(context: Context) {
        startQueueService(context)
    }

    private fun startQueueService(context: Context?) {
        if (context == null) {
            Log.d(TAG, "Cannot start download queue service, null context.")
            return
        }
        // Do not restart the download queue service while its
        // collector is alive. Audit-25 #19: isRunning alone
        // stranded the queue — the collector can end (drained
        // queue) while the service still exists, and trusting
        // the flag meant the newly queued download was never
        // started. Re-sending the intent revives the collector
        // in onStartCommand.
        if (DownloadQueueService.isRunning &&
            DownloadQueueService.activeQueueJob?.isActive == true
        ) {
            return
        }
        // Audit-27: startForegroundService can throw
        // (background-start restrictions on Android 12+,
        // dataSync budget exhausted). Inside ioSafe that
        // was only logError'd while the UI kept showing
        // IsPending forever. Start synchronously, log the
        // failure, and tell the user; the queue entry stays
        // persisted and init() retries on next foreground.
        try {
            val intent = DownloadQueueService.getIntent(context)
            ContextCompat.startForegroundService(context, intent)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start download queue service", t)
            showToast(R.string.download_failed, Toast.LENGTH_LONG)
        }
    }

    /** Cancels an active download or removes it from queue depending on where it is. */
    fun cancelDownload(id: Int) {
        Log.d(TAG, "Cancelling download: $id")

        // Audit-27 #10: find-or-remove is one atomic step
        // vs pop+register; cancelling the found instance
        // itself runs outside the lock (it is registered,
        // so no duplicate can be queued meanwhile).
        val currentInstance = synchronized(queueStateLock) {
            // Audit-27: skip terminal/superseded leftovers —
            // cancelling one is a no-op and would swallow
            // the cancel meant for a re-queued entry.
            val found = downloadInstances.value.find {
                it.downloadQueueWrapper.id == id &&
                    !it.isCompleted && !it.isFailed &&
                    !it.isCancelled && !it.isSuperseded
            }
            // Audit-30 B4: also drop any queued twin of an
            // active instance (legacy/restored queue) —
            // cancelling only the instance let the twin pop
            // and restart the download the user just stopped.
            remove(id)
            found
        }

        if (currentInstance != null) {
            currentInstance.cancelDownload()
        } else {
            // Audit-28 #5: a queued cancel left the
            // auto-resume registration behind, so init()
            // merged the cancelled download back into the
            // queue on next launch. The resume PACKAGE stays:
            // the partial (if any) is untouched and manual
            // resume remains possible.
            removeKey(KEY_RESUME_IN_QUEUE, id.toString())
            setQueueStatus(id, VideoDownloadManager.DownloadType.IsStopped)
        }
    }

    /** Removes all queued items */
    fun removeAllFromQueue() {
        removeAll().forEach { wrapper ->
            // Audit-28 #5: see cancelDownload.
            removeKey(KEY_RESUME_IN_QUEUE, wrapper.id.toString())
            setQueueStatus(wrapper.id, VideoDownloadManager.DownloadType.IsStopped)
        }
    }

    /** Removes all objects with the same id from the internal persistent queue  */
    fun removeFromQueue(id: Int) {
        // Audit-26 #23: this ran in a detached ioSafe launch.
        // A cancel followed by a fast re-download queued the
        // new entry first and the delayed removal then deleted
        // THAT; a queue pop in the window also started the
        // just-cancelled download. Removal is a StateFlow
        // update plus a status event — do it synchronously so
        // cancel is ordered against add/pop.
        remove(id)
        // Audit-28 #5: see cancelDownload.
        removeKey(KEY_RESUME_IN_QUEUE, id.toString())
        setQueueStatus(id, VideoDownloadManager.DownloadType.IsStopped)
    }

    /** Moves an already-queued download to a new position.
     * Missing, active, or cancelled items are not re-inserted. */
    fun reorderItem(downloadQueueWrapper: DownloadQueueWrapper, newPosition: Int) {
        // Audit-26 #23: same ordering argument as
        // removeFromQueue — two async drags could land in
        // reverse order.
        reorder(downloadQueueWrapper, newPosition)
    }

    /** Add a new object to the queue. Will not queue completed downloads or current downloads. */
    fun addToQueue(downloadQueueWrapper: DownloadQueueWrapper) {
        // Audit-29 B#32: safe {} swallowed every failure — the
        // user tapped Download and nothing happened, no toast,
        // no status. All callers are user taps; report it.
        try {
        val context = CloudStreamApp.context ?: return
        // Audit-18 #8: fresh read for the queue decision.
        val fileInfo = getDownloadFileInfo(context, downloadQueueWrapper.id, forceRefresh = true)
        // Audit-25 #3: isDownloadComplete requires the explicit
        // marker or a full byte count against an exact total;
        // an HLS estimate undershooting the written bytes used
        // to reject resume of a partial file forever. (Fork fix
        // audit #17: 98% is not complete either.)
        val isComplete = fileInfo?.isDownloadComplete == true
        // Do not queue completed files!
        if (isComplete) return

        if (add(downloadQueueWrapper)) {
            // Audit-28 #8: write the visual header/episode
            // cache at queue time, not only when the download
            // starts — a pending (queued) download was
            // invisible in Downloads until it popped. The
            // start path rewrites the same keys with the same
            // values; a queued cancel leaves the cache for the
            // redundant-key pruning, and the pending display
            // checks queue/instance presence, so no ghost.
            writePendingVisualCache(downloadQueueWrapper)
            setQueueStatus(downloadQueueWrapper.id, VideoDownloadManager.DownloadType.IsPending)
            startQueueService(context)
        }
        } catch (t: Throwable) {
            com.lagradost.cloudstream3.mvvm.logError(t)
            showToast(R.string.download_failed, Toast.LENGTH_LONG)
        }
    }

    private fun writePendingVisualCache(wrapper: DownloadQueueWrapper) {
        val now = System.currentTimeMillis()
        val item = wrapper.downloadItem
        if (item != null) {
            setKey(
                DOWNLOAD_HEADER_CACHE,
                item.resultId.toString(),
                DownloadObjects.DownloadHeaderCached(
                    apiName = item.apiName,
                    url = item.resultUrl,
                    type = item.resultType,
                    name = item.resultName,
                    poster = item.resultPoster,
                    id = item.resultId,
                    cacheTime = now,
                )
            )
            setKey(
                getFolderName(
                    DOWNLOAD_EPISODE_CACHE,
                    item.resultId.toString()
                ),
                item.episode.id.toString(),
                DownloadObjects.DownloadEpisodeCached(
                    name = item.episode.name,
                    poster = item.episode.poster,
                    episode = item.episode.episode,
                    season = item.episode.season,
                    id = item.episode.id,
                    parentId = item.episode.parentId,
                    score = item.episode.score,
                    description = item.episode.description,
                    cacheTime = now,
                )
            )
            return
        }
        val ep = wrapper.resumePackage?.item?.ep ?: return
        // Resume packages normally already have a header from
        // the first start; only fill a missing one (its result
        // URL is not stored in the package).
        if (getKey<DownloadObjects.DownloadHeaderCached>(
                DOWNLOAD_HEADER_CACHE,
                ep.parentId.toString()
            ) == null && ep.type != null
        ) {
            setKey(
                DOWNLOAD_HEADER_CACHE,
                ep.parentId.toString(),
                DownloadObjects.DownloadHeaderCached(
                    apiName = ep.sourceApiName ?: "",
                    url = "",
                    type = ep.type,
                    name = ep.mainName,
                    poster = ep.poster,
                    id = ep.parentId,
                    cacheTime = now,
                )
            )
        }
        setKey(
            getFolderName(
                DOWNLOAD_EPISODE_CACHE,
                ep.parentId.toString()
            ),
            ep.id.toString(),
            DownloadObjects.DownloadEpisodeCached(
                name = ep.name,
                poster = ep.poster,
                episode = ep.episode ?: 0,
                season = ep.season,
                id = ep.id,
                parentId = ep.parentId,
                score = null,
                description = null,
                cacheTime = now,
            )
        )
    }


    /** Refreshes the queue flow with the same value, but copied.
     * Good to run if the downloads are affected by some outside value change. */
    fun forceRefreshQueue() {
        _queue.update { localQueue ->
            localQueue.copyOf()
        }
    }
}