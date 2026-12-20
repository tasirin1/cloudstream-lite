package com.lagradost.cloudstream3.ui.download

import android.content.Context
import android.content.DialogInterface
import android.os.Environment
import android.os.StatFs
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.lifecycle.LiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lagradost.api.Log
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.isEpisodeBased
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.launchSafe
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.services.DownloadQueueService
import com.lagradost.cloudstream3.services.DownloadQueueService.Companion.downloadInstances
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getBasePath
import com.lagradost.cloudstream3.utils.AppContextUtils.getNameFull
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import com.lagradost.cloudstream3.utils.ConsistentLiveData
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.ioWork
import com.lagradost.cloudstream3.utils.DOWNLOAD_EPISODE_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_EPISODE_CACHE_BACKUP
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE_BACKUP
import com.lagradost.cloudstream3.utils.DataStore.getFolderName
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.DataStore.getKeys
import com.lagradost.cloudstream3.utils.DataStore.getSharedPrefs
import com.lagradost.cloudstream3.utils.DataStoreHelper.getAllResumeStateIds
import com.lagradost.cloudstream3.utils.DataStoreHelper.getLastWatched
import com.lagradost.cloudstream3.utils.ResourceLiveData
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.deleteFilesAndUpdateSettings
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.downloadDeleteEvent
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.getDownloadFileInfo
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.getDownloadQueuePackage
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.getDownloadResumePackage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class DownloadViewModel : ViewModel() {
    companion object {
        const val TAG = "DownloadViewModel"
    }

    private val _headerCards =
        ResourceLiveData<List<VisualDownloadCached.Header>>(Resource.Loading())
    val headerCards: LiveData<Resource<List<VisualDownloadCached.Header>>> = _headerCards

    private val _childCards = ResourceLiveData<List<VisualDownloadCached.Child>>(Resource.Loading())
    val childCards: LiveData<Resource<List<VisualDownloadCached.Child>>> = _childCards

    private val _usedBytes = ConsistentLiveData<Long>()
    val usedBytes: LiveData<Long> = _usedBytes

    private val _availableBytes = ConsistentLiveData<Long>()
    val availableBytes: LiveData<Long> = _availableBytes

    private val _downloadBytes = ConsistentLiveData<Long>()
    val downloadBytes: LiveData<Long> = _downloadBytes

    private val _selectedBytes = ConsistentLiveData<Long>(0)
    val selectedBytes: LiveData<Long> = _selectedBytes

    private val _selectedItemIds = ConsistentLiveData<Set<Int>?>(null)
    val selectedItemIds: LiveData<Set<Int>?> = _selectedItemIds

    init {
        // Keep the Downloads list in sync when a download is deleted/cancelled from
        // anywhere in the app (result page button, queue, notification, etc.). See
        // onDownloadDeleted for the rationale (issue #1227).
        downloadDeleteEvent += ::onDownloadDeleted
    }

    override fun onCleared() {
        downloadDeleteEvent -= ::onDownloadDeleted
        super.onCleared()
    }

    fun cancelSelection() {
        updateSelectedItems { null }
    }

    fun addSelected(itemId: Int) {
        updateSelectedItems { it?.plus(itemId) ?: setOf(itemId) }
    }

    fun removeSelected(itemId: Int) {
        updateSelectedItems { it?.minus(itemId) ?: emptySet() }
    }

    fun selectAllHeaders() {
        updateSelectedItems {
            _headerCards.success.orEmpty()
                .map { item -> item.data.id }.toSet()
        }
    }

    fun selectAllChildren() {
        updateSelectedItems {
            _childCards.success.orEmpty()
                .map { item -> item.data.id }.toSet()
        }
    }

    fun clearSelectedItems() {
        // We need this to be done immediately
        // so we can't use postValue
        updateSelectedItems { emptySet() }
    }

    fun isAllChildrenSelected(): Boolean {
        val currentSelected = selectedItemIds.value ?: return false
        val children = _childCards.success.orEmpty()
        return currentSelected.size == children.size && children.all { it.data.id in currentSelected }
    }

    fun isAllHeadersSelected(): Boolean {
        val currentSelected = selectedItemIds.value ?: return false
        val headers = _headerCards.success.orEmpty()
        return currentSelected.size == headers.size && headers.all { it.data.id in currentSelected }
    }

    private fun updateSelectedItems(action: (Set<Int>?) -> Set<Int>?) {
        val currentSelected = action(selectedItemIds.value)
        _selectedItemIds.postValue(currentSelected)
        postHeaders()
        postChildren()
        updateSelectedBytes()
    }

    private fun updateSelectedBytes() = viewModelScope.launchSafe {
        val selectedItemsList = getSelectedItemsData() ?: return@launchSafe
        val totalSelectedBytes = selectedItemsList.sumOf { it.totalBytes }
        _selectedBytes.postValue(totalSelectedBytes)
    }


    fun removeRedundantEpisodeKeys(context: Context, keys: List<Pair<Int, Int>>) {
        val settingsManager = context.getSharedPrefs()
        ioSafe {
            // Audit-5 #11: re-check at execution time. The
            // "redundant" verdict was computed earlier (a child
            // whose info key was momentarily absent), and this
            // block runs asynchronously — a download for such an
            // episode may have started in between, in which case
            // moving its freshly written cache key to the backup
            // folder would hide a live download from the UI
            // forever. Abort instead; the next refresh recomputes.
            if (DownloadQueueService.isRunning ||
                downloadInstances.value.isNotEmpty() ||
                DownloadQueueManager.queue.value.isNotEmpty()
            ) {
                return@ioSafe
            }
            settingsManager.edit {
                keys.forEach { (parentId, childId) ->
                    Log.i(TAG, "Removing download episode key: ${parentId}/${childId}")
                    val oldPath = getFolderName(
                        getFolderName(
                            DOWNLOAD_EPISODE_CACHE,
                            parentId.toString()
                        ),
                        childId.toString()
                    )
                    val newPath = getFolderName(
                        getFolderName(
                            DOWNLOAD_EPISODE_CACHE_BACKUP,
                            parentId.toString()
                        ),
                        childId.toString()
                    )

                    val oldPref = settingsManager.getString(oldPath, null)
                    // Cowardly future backup solution in case the key removal fails in some edge case.
                    // This and all backup keys may be removed in a future update if the key removal is proven to be robust.
                    this.putString(newPath, oldPref)
                    this.remove(oldPath)
                }
            }
        }
    }

    fun removeRedundantHeaderKeys(
        context: Context,
        cached: List<DownloadObjects.DownloadHeaderCached>,
        totalBytesUsedByChild: Map<Int, Long>,
        totalDownloads: Map<Int, Int>
    ) {
        val settingsManager = context.getSharedPrefs()
        ioSafe {
            // Audit-6 #5: the same execution-time re-check the
            // episode version got in Audit-5 #11 — the header
            // version was missed. The caller's "not downloading"
            // verdict predates a slow calculateDownloadStats, and
            // this block runs later; a series whose download
            // started in between would lose its header key here
            // and vanish from the Downloads screen for good
            // (header keys are written once, at download start).
            if (DownloadQueueService.isRunning ||
                downloadInstances.value.isNotEmpty() ||
                DownloadQueueManager.queue.value.isNotEmpty()
            ) {
                return@ioSafe
            }
           // Do not remove headers used by resume watching
            val resumeWatchingIds =
                getAllResumeStateIds()?.mapNotNull { id ->
                    getLastWatched(id)?.parentId
                }?.toSet() ?: emptySet()

            settingsManager.edit {
                cached.forEach { header ->
                    val downloads = totalDownloads[header.id] ?: 0

                    // Audit-25 #2: bytes <= 0 alone is not proof
                    // the header is redundant — a download whose
                    // total size is still unknown (chunked/HLS)
                    // or whose file does not exist yet reports
                    // 0 bytes, and pruning here removed its
                    // header permanently. Only a header with no
                    // downloads at all is redundant.
                    if (downloads <= 0 && !resumeWatchingIds.contains(header.id)) {
                        Log.i(TAG, "Removing download header key: ${header.id}")
                        val oldPAth = getFolderName(DOWNLOAD_HEADER_CACHE, header.id.toString())
                        val newPath =
                            getFolderName(DOWNLOAD_HEADER_CACHE_BACKUP, header.id.toString())
                        val oldPref = settingsManager.getString(oldPAth, null)
                        // Cowardly future backup solution in case the key removal fails in some edge case.
                        // This and all backup keys may be removed in a future update if the key removal is proven to be robust.
                        this.putString(newPath, oldPref)
                        this.remove(oldPAth)
                    }
                }
            }
        }
    }

    // Audit-25 #38: scan generations. Overlapping header/child
    // scans (delete + refresh, download events) could finish
    // out of order and the older scan posted last, resurrecting
    // deleted entries until the next refresh. Only the newest
    // scan of each list may post.
    private val headerScanGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private val childScanGeneration = java.util.concurrent.atomic.AtomicInteger(0)

    fun updateHeaderList(context: Context) = viewModelScope.launchSafe {
        // Do not push loading as it interrupts the UI
        //_headerCards.postValue(Resource.Loading())
        val generation = headerScanGeneration.incrementAndGet()

        val visual = ioWork {
            val children = context.getKeys(DOWNLOAD_EPISODE_CACHE)
                .mapNotNull { context.getKey<DownloadObjects.DownloadEpisodeCached>(it) }
                .distinctBy { it.id } // Remove duplicates

            val isCurrentlyDownloading =
                DownloadQueueService.isRunning || downloadInstances.value.isNotEmpty() || DownloadQueueManager.queue.value.isNotEmpty()

            val downloadStats =
                calculateDownloadStats(context, children)

            val cached = context.getKeys(DOWNLOAD_HEADER_CACHE)
                .mapNotNull { context.getKey<DownloadObjects.DownloadHeaderCached>(it) }

            // Download stats and header keys may change when downloading.
            // To prevent the downloader and key removal from colliding, simply do not prune keys when downloading.
            if (!isCurrentlyDownloading) {
                removeRedundantHeaderKeys(
                    context,
                    cached,
                    downloadStats.totalBytesUsedByChild,
                    downloadStats.totalDownloads
                )
            }
            // Audit-5 #11: episode keys get the same
            // not-while-downloading guard as header keys above —
            // they used to be pruned unconditionally (and the
            // function re-checks again at execution time).
            if (!isCurrentlyDownloading) {
                removeRedundantEpisodeKeys(context, downloadStats.redundantDownloads)
            }

            createVisualDownloadList(
                context,
                cached,
                downloadStats.totalBytesUsedByChild,
                downloadStats.currentBytesUsedByChild,
                downloadStats.totalDownloads,
                downloadStats.completeDownloads,
                downloadStats.unknownTotalParents
            )
        }

        if (generation != headerScanGeneration.get()) return@launchSafe
        updateStorageStats(visual)
        postHeaders(visual)
    }

    fun postHeaders(newValue: List<VisualDownloadCached.Header>? = null) {
        val newValue = newValue ?: _headerCards.success ?: return
        val selection = selectedItemIds.value ?: emptySet()
        _headerCards.postValue(Resource.Success(newValue.map {
            it.copy(
                isSelected = selection.contains(
                    it.data.id
                )
            )
        }))
    }

    fun postChildren(newValue: List<VisualDownloadCached.Child>? = null) {
        val newValue = newValue ?: _childCards.success ?: return
        val selection = selectedItemIds.value ?: emptySet()
        _childCards.postValue(Resource.Success(newValue.map {
            it.copy(
                isSelected = selection.contains(
                    it.data.id
                )
            )
        }))
    }

    private data class DownloadStats(
        val totalBytesUsedByChild: Map<Int, Long>,
        val currentBytesUsedByChild: Map<Int, Long>,
        val totalDownloads: Map<Int, Int>,
        // Audit-25 #3: per-parent count of downloads resolved
        // complete without trusting an HLS estimate.
        val completeDownloads: Map<Int, Int>,
        /** Parent ID to child ID. Keys to be removed. */
        val redundantDownloads: List<Pair<Int, Int>>,
        // Audit-28 #6: parents with an unfinished child whose
        // total is unknown; their header total displays as
        // unknown (0), not current == total (100%).
        val unknownTotalParents: Set<Int> = emptySet()
    )

    private fun calculateDownloadStats(
        context: Context,
        children: List<DownloadObjects.DownloadEpisodeCached>
    ): DownloadStats {
        // parentId : bytes
        val totalBytesUsedByChild = mutableMapOf<Int, Long>()
        // parentId : bytes
        val currentBytesUsedByChild = mutableMapOf<Int, Long>()
        // parentId : downloadsCount
        val totalDownloads = mutableMapOf<Int, Int>()
        val completeDownloads = mutableMapOf<Int, Int>()
        val redundantDownloads = mutableListOf<Pair<Int, Int>>()
        val unknownTotalParents = mutableSetOf<Int>()

        children.forEach { child ->
            val childFile = getDownloadFileInfo(context, child.id)
            // Audit-25 #2: a persisted resume/queue package
            // means this episode is a real pending download
            // whose file may not exist yet (or is still tiny);
            // it must not be pruned as redundant, and it counts
            // as a download so its header survives too.
            val hasResumePackage = getDownloadResumePackage(context, child.id) != null ||
                getDownloadQueuePackage(context, child.id) != null
            // Audit-28 #8: queued/active pending downloads have
            // no resume key yet (written at start) — the queue
            // and instance lists are the pending truth.
            val isPending = hasResumePackage ||
                DownloadQueueManager.queue.value.any { it.id == child.id } ||
                downloadInstances.value.any {
                    it.downloadQueueWrapper.id == child.id &&
                        !it.isCompleted && !it.isFailed &&
                        !it.isCancelled && !it.isSuperseded
                }

            if (childFile == null) {
                // It may not be a redundant child if something is currently downloading.
                // DOWNLOAD_EPISODE_CACHE gets created before KEY_DOWNLOAD_INFO in the downloader
                // leading to valid situations where getDownloadFileInfo is null, but we do not want to remove DOWNLOAD_EPISODE_CACHE
                if (isPending) {
                    totalDownloads.merge(child.parentId, 1, Int::plus)
                    unknownTotalParents.add(child.parentId)
                } else if (!DownloadQueueService.isRunning && downloadInstances.value.isEmpty() && DownloadQueueManager.queue.value.isEmpty()) {
                    redundantDownloads.add(child.parentId to child.id)
                }
                return@forEach
            }
            if (childFile.fileLength <= 1) {
                // Audit-5 #30: zero/one-byte entries used to be
                // skipped outright — never counted, never shown
                // in the downloads list, and never pruned, so a
                // download that died before writing anything left
                // a permanent ghost entry the user could not see
                // or delete. Treat them like missing file info
                // above: redundant when nothing is downloading.
                if (isPending) {
                    totalDownloads.merge(child.parentId, 1, Int::plus)
                    unknownTotalParents.add(child.parentId)
                } else if (!DownloadQueueService.isRunning && downloadInstances.value.isEmpty() && DownloadQueueManager.queue.value.isEmpty()) {
                    redundantDownloads.add(child.parentId to child.id)
                }
                return@forEach
            }

            // Audit-25 #2: totalBytes <= 0 means the total is
            // unknown, not that nothing was downloaded; the
            // bytes already on disk are the floor.
            val flen = childFile.fileLength
            val len = maxOf(childFile.totalBytes, flen)
            // Audit-28 #6: unfinished + no total ahead of the
            // file = unknown total for this parent.
            if (!childFile.isDownloadComplete &&
                childFile.totalBytes <= flen
            ) {
                unknownTotalParents.add(child.parentId)
            }

            totalBytesUsedByChild.merge(child.parentId, len, Long::plus)
            currentBytesUsedByChild.merge(child.parentId, flen, Long::plus)
            totalDownloads.merge(child.parentId, 1, Int::plus)
            if (childFile.isDownloadComplete) {
                completeDownloads.merge(child.parentId, 1, Int::plus)
            }
        }
        return DownloadStats(
            totalBytesUsedByChild,
            currentBytesUsedByChild,
            totalDownloads,
            completeDownloads,
            redundantDownloads,
            unknownTotalParents
        )
    }

    private fun createVisualDownloadList(
        context: Context,
        cached: List<DownloadObjects.DownloadHeaderCached>,
        totalBytesUsedByChild: Map<Int, Long>,
        currentBytesUsedByChild: Map<Int, Long>,
        totalDownloads: Map<Int, Int>,
        completeDownloads: Map<Int, Int>,
        unknownTotalParents: Set<Int> = emptySet()
    ): List<VisualDownloadCached.Header> {
        return cached.mapNotNull {
            val downloads = totalDownloads[it.id] ?: 0
            val bytes = totalBytesUsedByChild[it.id] ?: 0
            val currentBytes = currentBytesUsedByChild[it.id] ?: 0

            // Audit-28 #8: a pending download has downloads > 0
            // with 0 bytes; filtering on bytes hid it.
            if (downloads <= 0) {
                return@mapNotNull null
            }

            val isSelected = selectedItemIds.value?.contains(it.id) ?: false
            val movieEpisode =
                if (it.type.isEpisodeBased()) null else context.getKey<DownloadObjects.DownloadEpisodeCached>(
                    DOWNLOAD_EPISODE_CACHE,
                    getFolderName(it.id.toString(), it.id.toString())
                )

            VisualDownloadCached.Header(
                currentBytes = currentBytes,
                // Audit-28 #6: unknown total stays 0 (adapter
                // shows current size; progress is not 100%).
                totalBytes = if (it.id in unknownTotalParents) 0 else bytes,
                data = it,
                child = movieEpisode,
                totalDownloads = downloads,
                isSelected = isSelected,
                // Audit-25 #3: header is done only when every
                // counted child resolved complete.
                isComplete = downloads > 0 &&
                    (completeDownloads[it.id] ?: 0) >= downloads,
            )
            // Prevent order being almost completely random,
            // making things difficult to find.
        }.sortedWith(compareBy<VisualDownloadCached.Header> {
            // Sort by isEpisodeBased() ascending. We put those that
            // are episode based at the bottom for UI purposes and to
            // make it easier to find by grouping them together.
            it.data.type.isEpisodeBased()
        }.thenBy {
            // Then we sort alphabetically by name (case-insensitive).
            // Again, we do this to make things easier to find.
            it.data.name.lowercase()
        })
    }

    // Audit-9 #5: this ViewModel is activity-scoped and shared
    // by every folder's child fragment, and _childCards is a
    // single stream — a slow scan of folder A used to post A's
    // episodes into folder B's screen (where play/delete then
    // acted on A's episodes). Remember the latest folder asked
    // for and drop results for any other.
    @Volatile
    private var currentChildFolder: String? = null

    fun updateChildList(context: Context, folder: String) = viewModelScope.launchSafe {
        currentChildFolder = folder
        // Audit-25 #38: generation guard for same-folder scans
        // too (the folder check alone let an older scan of the
        // same folder post after a newer one).
        val generation = childScanGeneration.incrementAndGet()
        _childCards.postValue(Resource.Loading()) // always push loading

        val visual = withContext(Dispatchers.IO) {
            context.getKeys(folder).mapNotNull { key ->
                context.getKey<DownloadObjects.DownloadEpisodeCached>(key)
            }.mapNotNull {
                val isSelected = selectedItemIds.value?.contains(it.id) ?: false
                val info = getDownloadFileInfo(context, it.id)
                if (info == null) {
                    // Audit-28 #8: pending child with no file
                    // yet still shows (0 / unknown); a cancelled
                    // ghost cache entry does not, because it is
                    // in neither queue, instances, nor resume.
                    val isPending =
                        DownloadQueueManager.queue.value.any { q -> q.id == it.id } ||
                            downloadInstances.value.any { instance ->
                                instance.downloadQueueWrapper.id == it.id &&
                                    !instance.isCompleted && !instance.isFailed &&
                                    !instance.isCancelled && !instance.isSuperseded
                            } ||
                            getDownloadResumePackage(context, it.id) != null ||
                            getDownloadQueuePackage(context, it.id) != null
                    if (!isPending) return@mapNotNull null
                    return@mapNotNull VisualDownloadCached.Child(
                        currentBytes = 0,
                        totalBytes = 0,
                        isSelected = isSelected,
                        data = it,
                        isComplete = false,
                    )
                }
                VisualDownloadCached.Child(
                    currentBytes = info.fileLength,
                    // Audit-28 #6: unfinished + estimate/unknown
                    // at or below the written bytes = unknown
                    // total (0), not fileLength (100%).
                    totalBytes = if (info.isDownloadComplete) {
                        maxOf(info.totalBytes, info.fileLength)
                    } else {
                        info.totalBytes.takeIf { it > info.fileLength }
                            ?: 0L
                    },
                    isSelected = isSelected,
                    data = it,
                    isComplete = info.isDownloadComplete,
                )
            }
        }.sortedWith(
            compareBy(
                // Sort by season first, and then by episode number,
                // to ensure sorting is consistent.
                { it.data.season ?: 0 },
                { it.data.episode }
            ))

        if (currentChildFolder == folder &&
            generation == childScanGeneration.get()
        ) {
            postChildren(visual)
        }
    }

    private fun removeItems(idsToRemove: Set<Int>) = viewModelScope.launchSafe {
        _selectedItemIds.postValue(null)
        postHeaders(_headerCards.success?.filter { it.data.id !in idsToRemove })
        postChildren(_childCards.success?.filter { it.data.id !in idsToRemove })
    }

    /**
     * Refreshes the Downloads screen in real time when a download is deleted/cancelled.
     */
    private fun onDownloadDeleted(id: Int) {
        // Keep multi-select state consistent: forget the removed id if it was selected.
        updateSelectedItems { it?.minus(id) }

        val context = CloudStreamApp.context ?: return
        updateHeaderList(context)
        postChildren(_childCards.success?.filterNot { it.data.id == id })
    }

    private fun updateStorageStats(visual: List<VisualDownloadCached.Header>) {
        try {
            // Audit-4 #38: this always measured the primary
            // external storage, even when the user's download
            // folder lives on another volume (SD card / USB drive
            // on the STB) — the stats then described the wrong
            // disk. Measure the volume holding the actual
            // download base path; fall back to the primary volume
            // when the base path has no filesystem path (pure SAF
            // tree) or does not exist yet.
            val basePath = CloudStreamApp.context?.getBasePath()?.first?.filePath()
            val statPath = basePath
                ?.takeIf { it.isNotBlank() }
                ?.let { path ->
                    generateSequence(java.io.File(path)) { it.parentFile }
                        .firstOrNull { it.exists() }?.path
                }
                ?: Environment.getExternalStorageDirectory().path
            val stat = StatFs(statPath)
            val localBytesAvailable = stat.availableBytes
            val localTotalBytes = stat.blockSizeLong * stat.blockCountLong
            val localDownloadedBytes = visual.sumOf { it.totalBytes }
            val localUsedBytes = localTotalBytes - localBytesAvailable
            _usedBytes.postValue(localUsedBytes)
            _availableBytes.postValue(localBytesAvailable)
            _downloadBytes.postValue(localDownloadedBytes)
        } catch (t: Throwable) {
            _downloadBytes.postValue(0)
            logError(t)
        }
    }

    fun handleMultiDelete(context: Context) = viewModelScope.launchSafe {
        val selectedItemsList = getSelectedItemsData().orEmpty()
        val deleteData = processSelectedItems(context, selectedItemsList)
        val message = buildDeleteMessage(context, deleteData)
        showDeleteConfirmationDialog(context, message, deleteData.ids, deleteData.parentIds)
    }

    fun handleSingleDelete(
        context: Context,
        itemId: Int
    ) = viewModelScope.launchSafe {
        val itemData = getItemDataFromId(itemId)
        val deleteData = processSelectedItems(context, itemData)
        val message = buildDeleteMessage(context, deleteData)
        showDeleteConfirmationDialog(context, message, deleteData.ids, deleteData.parentIds)
    }

    private fun processSelectedItems(
        context: Context,
        selectedItemsList: List<VisualDownloadCached>
    ): DeleteData {
        val names = mutableListOf<String>()
        val seriesNames = mutableListOf<String>()

        val ids = mutableSetOf<Int>()
        val parentIds = mutableSetOf<Int>()

        var parentName: String? = null

        // Audit-26 #21: the episode cache was re-scanned and
        // re-parsed in full for EVERY selected series header —
        // deleting N series cost N full scans of every cached
        // episode. Scan once, group by parent, reuse.
        val episodeIdsByParent by lazy {
            context.getKeys(DOWNLOAD_EPISODE_CACHE)
                .mapNotNull {
                    context.getKey<DownloadObjects.DownloadEpisodeCached>(it)
                }
                .groupBy({ it.parentId }, { it.id })
        }

        selectedItemsList.forEach { item ->
            when (item) {
                is VisualDownloadCached.Header -> {
                    if (item.data.type.isEpisodeBased()) {
                        ids.addAll(episodeIdsByParent[item.data.id].orEmpty())
                        parentIds.add(item.data.id)

                        val episodeInfo = "${item.data.name} (${item.totalDownloads} ${
                            context.resources.getQuantityString(
                                R.plurals.episodes,
                                item.totalDownloads
                            ).lowercase()
                        })"
                        seriesNames.add(episodeInfo)
                    } else {
                        ids.add(item.data.id)
                        names.add(item.data.name)
                    }
                }

                is VisualDownloadCached.Child -> {
                    ids.add(item.data.id)
                    val parent = context.getKey<DownloadObjects.DownloadHeaderCached>(
                        DOWNLOAD_HEADER_CACHE,
                        item.data.parentId.toString()
                    )
                    parentName = parent?.name
                    names.add(
                        context.getNameFull(
                            item.data.name,
                            item.data.episode,
                            item.data.season
                        )
                    )
                }
            }
        }

        return DeleteData(ids, parentIds, seriesNames, names, parentName)
    }

    private fun buildDeleteMessage(
        context: Context,
        data: DeleteData
    ): String {
        val formattedNames = data.names.sortedBy { it.lowercase() }
            .joinToString(separator = "\n") { "• $it" }
        val formattedSeriesNames = data.seriesNames.sortedBy { it.lowercase() }
            .joinToString(separator = "\n") { "• $it" }

        return when {
            data.seriesNames.isNotEmpty() && data.names.isEmpty() -> {
                context.getString(R.string.delete_message_series_only).format(formattedSeriesNames)
            }

            data.ids.count() == 1 -> {
                context.getString(R.string.delete_message).format(
                    data.names.firstOrNull()
                )
            }

            data.parentName != null && data.names.isNotEmpty() -> {
                context.getString(R.string.delete_message_series_episodes)
                    .format(data.parentName, formattedNames)
            }

            data.seriesNames.isNotEmpty() -> {
                val seriesSection = context.getString(R.string.delete_message_series_section)
                    .format(formattedSeriesNames)
                context.getString(R.string.delete_message_multiple)
                    .format(formattedNames) + "\n\n" + seriesSection
            }

            else -> context.getString(R.string.delete_message_multiple).format(formattedNames)
        }
    }

    private fun showDeleteConfirmationDialog(
        context: Context,
        message: String,
        ids: Set<Int>,
        parentIds: Set<Int>
    ) {
        val builder = AlertDialog.Builder(context)
        val dialogClickListener =
            DialogInterface.OnClickListener { _, which ->
                when (which) {
                    DialogInterface.BUTTON_POSITIVE -> {
                        viewModelScope.launchSafe {
                            deleteFilesAndUpdateSettings(context, ids, this) { successfulIds ->
                                // We always remove parent because if we are deleting from here
                                // and we have it as non-empty, it was triggered on
                                // parent header card
                                removeItems(successfulIds + parentIds)
                            }
                        }
                    }

                    DialogInterface.BUTTON_NEGATIVE -> {
                        // Do nothing on cancel
                    }
                }
            }

        try {
            val title = if (ids.count() == 1) {
                R.string.delete_file
            } else R.string.delete_files
            builder.setTitle(title)
                .setMessage(message)
                .setPositiveButton(R.string.delete, dialogClickListener)
                .setNegativeButton(R.string.cancel, dialogClickListener)
                .show().setDefaultFocus()
        } catch (e: Exception) {
            logError(e)
        }
    }

    private fun getSelectedItemsData(): List<VisualDownloadCached>? {
        val headers = _headerCards.success.orEmpty()
        val children = _childCards.success.orEmpty()

        return selectedItemIds.value?.mapNotNull { id ->
            headers.find { it.data.id == id } ?: children.find { it.data.id == id }
        }
    }

    private fun getItemDataFromId(itemId: Int): List<VisualDownloadCached> {
        return (_headerCards.success.orEmpty() + _childCards.success.orEmpty()).filter { it.data.id == itemId }
    }

    fun clearChildren() {
        _childCards.postValue(Resource.Loading())
    }

    private data class DeleteData(
        val ids: Set<Int>,
        val parentIds: Set<Int>,
        val seriesNames: List<String>,
        val names: List<String>,
        val parentName: String?
    )
}
