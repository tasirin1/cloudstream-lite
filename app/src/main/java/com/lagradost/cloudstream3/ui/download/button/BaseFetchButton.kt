package com.lagradost.cloudstream3.ui.download.button

import android.content.Context
import android.text.format.Formatter.formatShortFileSize
import android.util.AttributeSet
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.LayoutRes
import androidx.core.view.isVisible
import androidx.core.widget.ContentLoadingProgressBar
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.mainWork
import com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager

typealias DownloadStatusTell = VideoDownloadManager.DownloadType

data class DownloadMetadata(
    var id: Int,
    var downloadedLength: Long,
    var totalLength: Long,
    var status: DownloadStatusTell? = null
) {
    val progressPercentage: Long
        // Audit-26 #18: totalLength + 1 overflowed at
        // Long.MAX_VALUE and downloadedLength * 100 for huge
        // declared totals; ratio in Double cannot overflow.
        get() = if (downloadedLength < 1024 || totalLength <= 0) 0 else maxOf(
            0,
            minOf(
                100,
                (downloadedLength.toDouble() / totalLength.toDouble() * 100).toLong()
            )
        )
}

abstract class BaseFetchButton(context: Context, attributeSet: AttributeSet) :
    FrameLayout(context, attributeSet) {

    var persistentId: Int? = null // used to save sessions

    lateinit var progressBar: ContentLoadingProgressBar
    var progressText: TextView? = null

    
    protected var isZeroBytes: Boolean = true

    // Audit-26 #7: isZeroBytes starts true and the real file
    // info arrives asynchronously in setPersistentId. A fast
    // tap in that window read "zero bytes", removed the
    // resume package and started a FRESH download over an
    // existing partial file. Until the info for the current
    // id has loaded, the click handler must not act on the
    // zero-bytes guess.
    @Volatile
    protected var isFileInfoLoaded: Boolean = false

    // Audit-28 #7: generation for posted progress updates; a
    // recycle/reset invalidates progress posts queued for the
    // previous item. Declared before init{} calls
    // resetViewData().
    protected val progressGeneration =
        java.util.concurrent.atomic.AtomicInteger(0)

    fun inflate(@LayoutRes layout: Int) {
        inflate(context, layout, this)
    }

    init {
        @Suppress("LeakingThis")
        resetViewData()
    }

    var doSetProgress = true

    open fun resetViewData() {
        progressText = null
        isZeroBytes = true
        isFileInfoLoaded = false
        doSetProgress = true
        persistentId = null
        currentMetaData = DownloadMetadata(0, 0, 0, null)
        progressGeneration.incrementAndGet()
        if (::progressBar.isInitialized) {
            progressBar.clearAnimation()
            progressBar.progress = 0
        }
    }

    var currentMetaData: DownloadMetadata =
        DownloadMetadata(0, 0, 0, null)

    fun setPersistentId(id: Int) {
        // Audit-26 #7: re-binding the same id (attach after
        // detach) keeps the already-loaded verdict; a new id
        // starts unloaded again.
        // Audit-28 #7: a recycled view bound to a new id kept
        // the previous item's status/progress until the async
        // load landed (forever when no file info exists).
        // Clear it synchronously on an id change.
        if (persistentId != null && persistentId != id) {
            isFileInfoLoaded = false
            isZeroBytes = true
            currentMetaData = DownloadMetadata(id, 0, 0, null)
            progressGeneration.incrementAndGet()
            if (::progressBar.isInitialized) {
                progressBar.clearAnimation()
                progressBar.progress = 0
            }
            progressText?.isVisible = false
            setStatus(null)
        } else if (persistentId != id) {
            isFileInfoLoaded = false
        }
        persistentId = id
        currentMetaData.id = id

        if (!doSetProgress) {
            // The caller manages progress itself (done state
            // applied via applyMetaData); nothing to load.
            isFileInfoLoaded = true
            return
        }
        val appContext = context.applicationContext

        ioSafe {
            val savedData = VideoDownloadManager.getDownloadFileInfo(appContext, id)
            mainWork {
                // Audit-25 #25: the view may have been recycled
                // to a different item while the file info was
                // loading; applying the old id's progress/status
                // painted the wrong download state on it.
                if (persistentId != id) return@mainWork
                isFileInfoLoaded = true
                if (savedData == null &&
                    DownloadQueueManager.queue.value.any { it.id == id }
                ) {
                    // Audit-27: queued with no file yet — the
                    // button kept its init/download look
                    // instead of the queued (waiting) state.
                    applyMetaData(id, 0, 0, knownComplete = false)
                } else if (savedData != null) {
                    val downloadedBytes = savedData.fileLength
                    val totalBytes = savedData.totalBytes

                    setProgress(downloadedBytes, totalBytes)
                    // Audit-25 #3: pass the resolved completion
                    // verdict; the byte comparison alone would
                    // call a partial HLS file done when its
                    // estimated total undershoots.
                    applyMetaData(id, downloadedBytes, totalBytes, savedData.isDownloadComplete)
                } else {
                    // Audit-28 #7: no file and not queued is the
                    // init state, not whatever a recycled view
                    // showed before.
                    isZeroBytes = true
                    currentMetaData = DownloadMetadata(id, 0, 0, null)
                    setProgress(0, 0)
                    setStatus(null)
                }
            }
        }
    }

    abstract fun setStatus(status: VideoDownloadManager.DownloadType?)

    fun getStatus(
        id: Int,
        downloadedBytes: Long,
        totalBytes: Long,
        // Audit-25 #3: when the caller resolved completion from
        // the stored file info (explicit marker / exact total),
        // that verdict is authoritative — an HLS estimated total
        // must not be compared against the written bytes.
        knownComplete: Boolean? = null
    ): DownloadStatusTell {
        // some extra padding for just in case
        // Audit-27: a queued episode whose status entry is
        // missing (fresh process, status cleared) read as
        // Paused/Done from the byte count; the queue itself
        // is the truth for the waiting state.
        return VideoDownloadManager.downloadStatus[id]
            ?: if (DownloadQueueManager.queue.value.any { it.id == id }) {
                DownloadStatusTell.IsPending
            } else if (knownComplete ?: (totalBytes > 0 && downloadedBytes > 1024L &&
                    downloadedBytes + 1024L >= totalBytes)
            ) {
                DownloadStatusTell.IsDone
            } else DownloadStatusTell.IsPaused
    }

    fun applyMetaData(
        id: Int,
        downloadedBytes: Long,
        totalBytes: Long,
        knownComplete: Boolean? = null
    ) {
        val status = getStatus(id, downloadedBytes, totalBytes, knownComplete)

        currentMetaData.apply {
            this.id = id
            this.downloadedLength = downloadedBytes
            this.totalLength = totalBytes
            this.status = status
        }
        // Audit-26 #7: the caller supplied real byte counts,
        // so the zero-bytes verdict is trustworthy now.
        if (persistentId == id) {
            isZeroBytes = downloadedBytes == 0L
            isFileInfoLoaded = true
        }
        setStatus(status)
    }

    open fun setProgress(downloadedBytes: Long, totalBytes: Long) {
        isZeroBytes = downloadedBytes == 0L
        // Audit-28 #7: drop this post if the view is recycled
        // or reset before it runs.
        val generation = progressGeneration.get()
        progressBar.post {
            if (generation != progressGeneration.get()) return@post
            val steps = 10000L
            progressBar.max = steps.toInt()
            // div by zero error and 1 byte off is ok impo

            // Audit-26 #18: see progressPercentage — no
            // overflowing multiply/divide on huge totals.
            val progress = if (totalBytes <= 0) 0 else
                (downloadedBytes.toDouble() / totalBytes.toDouble() * steps)
                    .toInt().coerceIn(0, steps.toInt())

            val animation = ProgressBarAnimation(
                progressBar,
                progressBar.progress.toFloat(),
                progress.toFloat()
            ).apply {
                fillAfter = true
                duration =
                    if (progress > progressBar.progress) // we don't want to animate backward changes in progress
                        100
                    else
                        0L
            }

            if (isZeroBytes) {
                progressText?.isVisible = false
            } else {
                if (doSetProgress) {
                    progressText?.apply {
                        val currentFormattedSizeString =
                            formatShortFileSize(context, downloadedBytes)
                        // Audit-28 #6: unknown total (0) shows
                        // only the downloaded size, not "x / 0 B"
                        // and never a fabricated 100%.
                        text = if (totalBytes > 0) {
                            val totalFormattedSizeString =
                                formatShortFileSize(context, totalBytes)
                            context?.getString(R.string.download_size_format)
                                ?.format(currentFormattedSizeString, totalFormattedSizeString)
                        } else {
                            currentFormattedSizeString
                        }
                    }
                }
            }

            progressBar.startAnimation(animation)
        }
    }

    fun downloadStatusEvent(data: Pair<Int, VideoDownloadManager.DownloadType>) {
        val (id, status) = data
        if (id == persistentId) {
            currentMetaData.status = status
            setStatus(status)
        }
    }

    fun downloadDeleteEvent(data: Int) {
        if (data == persistentId) {
            resetView()
        }
    }

    fun downloadProgressEvent(data: Triple<Int, Long, Long>) {
        val (id, bytesDownloaded, bytesTotal) = data
        if (id == persistentId) {
            currentMetaData.downloadedLength = bytesDownloaded
            currentMetaData.totalLength = bytesTotal

            setProgress(bytesDownloaded, bytesTotal)
        }
    }

    override fun onAttachedToWindow() {
        VideoDownloadManager.downloadStatusEvent += ::downloadStatusEvent
        VideoDownloadManager.downloadDeleteEvent += ::downloadDeleteEvent
        VideoDownloadManager.downloadProgressEvent += ::downloadProgressEvent

        val pid = persistentId
        if (pid != null) {
            // refresh in case of onDetachedFromWindow -> onAttachedToWindow while still being ???????
            setPersistentId(pid)
        }

        super.onAttachedToWindow()
    }

    override fun onDetachedFromWindow() {
        VideoDownloadManager.downloadStatusEvent -= ::downloadStatusEvent
        VideoDownloadManager.downloadDeleteEvent -= ::downloadDeleteEvent
        VideoDownloadManager.downloadProgressEvent -= ::downloadProgressEvent

        super.onDetachedFromWindow()
    }

    /**
     * No checks required. Arg will always include a download with current id
     * */
    abstract fun updateViewOnDownload(metadata: DownloadMetadata)

    /**
     * Get a clean slate again, might be useful in recyclerview?
     * */
    abstract fun resetView()
}
