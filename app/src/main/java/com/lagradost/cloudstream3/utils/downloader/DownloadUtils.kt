package com.lagradost.cloudstream3.utils.downloader

import android.content.Context
import android.graphics.Bitmap
import androidx.core.graphics.drawable.toBitmap
import coil3.SingletonImageLoader
import coil3.asDrawable
import coil3.request.ImageRequest
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.SuccessResult
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.result.ExtractorSubtitleLink
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.UiText
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getBasePath
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getFileName
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getFolder
import com.lagradost.cloudstream3.utils.txt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking

/** Separate object with helper functions for the downloader */
object DownloadUtils {
    // Fork fix (audit #16): this cache used to grow without bound for
    // the whole process lifetime; on the low-RAM STB target that is a
    // slow memory leak. Cap it as a small access-ordered LRU instead.
    private val cachedBitmaps = object : LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Bitmap>?
        ): Boolean = size > 32
    }
    // Audit-25 #24: failed poster loads were retried on every
    // notification update (progress ticks), hammering the host
    // and stalling the builder. Remember failures briefly.
    private val failedBitmaps = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Long>?
        ): Boolean = size > 32
    }
    private const val FAILED_BITMAP_RETRY_MS = 10 * 60 * 1000L
    // Audit-27: striped locks for in-flight poster fetches.
    // On a cache miss every concurrent caller (progress
    // notifications ~1x/sec per download, several downloads
    // sharing a poster) fetched the same URL at once; the
    // cache/failed checks above only help after the first
    // fetch lands. Same key always maps to the same stripe,
    // waiters re-check the cache inside and reuse it.
    private val bitmapFetchStripes = Array(64) { Any() }
    // Notification/media large icons never need a full-size
    // poster; decoding one held megabytes per cached bitmap.
    private const val MAX_BITMAP_PX = 512

    internal fun Context.getImageBitmapFromUrl(
        url: String,
        headers: Map<String, String>? = null,
        // Audit-26 #22: callers that re-post the bitmap every
        // second (download notifications) ask for a small one;
        // the size is part of the cache key so a small and a
        // large copy never alias.
        maxPx: Int = MAX_BITMAP_PX
    ): Bitmap? = safe {
        // Audit-29 B#9: length-prefixed key parts — joining
        // headers with &/= let different header sets collide
        // ({"a":"b&c=d"} vs {"a":"b","c":"d"}), serving a poster
        // fetched with the wrong headers.
        val cacheKey = buildString {
            append(url.length).append(':').append(url)
            append('@').append(maxPx)
            headers?.entries?.sortedBy { it.key }?.forEach { (k, v) ->
                append('#').append(k.length).append(':').append(k)
                append('=').append(v.length).append(':').append(v)
            }
        }
        synchronized(cachedBitmaps) { cachedBitmaps[cacheKey] }?.let {
            return@safe it
        }
        synchronized(failedBitmaps) {
            val failedAt = failedBitmaps[cacheKey]
            if (failedAt != null &&
                System.currentTimeMillis() - failedAt < FAILED_BITMAP_RETRY_MS
            ) {
                return@safe null
            }
        }

        val stripe = bitmapFetchStripes[
            (cacheKey.hashCode() and Int.MAX_VALUE) % bitmapFetchStripes.size
        ]
        synchronized(stripe) {
        // Audit-27: re-check inside the stripe — the caller
        // ahead of us may have just cached this poster (or
        // recorded its failure).
        synchronized(cachedBitmaps) { cachedBitmaps[cacheKey] }?.let {
            return@safe it
        }
        synchronized(failedBitmaps) {
            val failedAt = failedBitmaps[cacheKey]
            if (failedAt != null &&
                System.currentTimeMillis() - failedAt < FAILED_BITMAP_RETRY_MS
            ) {
                return@safe null
            }
        }

        val imageLoader = SingletonImageLoader.get(this)

        val request = ImageRequest.Builder(this)
            .data(url)
            .size(maxPx, maxPx)
            // Audit-25 #24: headers used to go into Coil extras,
            // which the network fetcher never reads — poster
            // hosts requiring Referer/User-Agent always failed.
            .httpHeaders(NetworkHeaders.Builder().also { headerBuilder ->
                headerBuilder["User-Agent"] = USER_AGENT
                headers?.forEach { (key, value) ->
                    headerBuilder[key] = value
                }
            }.build())
            .build()

        val bitmap = runBlocking {
            val result = imageLoader.execute(request)
            (result as? SuccessResult)?.image?.asDrawable(applicationContext.resources)
                ?.toBitmap()
        }

        if (bitmap != null) {
            synchronized(cachedBitmaps) {
                if (!cachedBitmaps.containsKey(cacheKey)) cachedBitmaps[cacheKey] = bitmap
            }
            synchronized(failedBitmaps) { failedBitmaps.remove(cacheKey) }
        } else {
            synchronized(failedBitmaps) {
                failedBitmaps[cacheKey] = System.currentTimeMillis()
            }
        }

        return@safe bitmap
        }
    }

    //calculate the time
    internal fun getEstimatedTimeLeft(
        context: Context,
        bytesPerSecond: Long,
        progress: Long,
        total: Long
    ): String {
        if (bytesPerSecond <= 0) return ""
        val timeInSec = (total - progress) / bytesPerSecond
        val hrs = timeInSec / 3600
        val mins = (timeInSec % 3600) / 60
        val secs = timeInSec % 60
        val timeFormated: UiText? = when {
            hrs > 0 -> txt(
                R.string.download_time_left_hour_min_sec_format,
                hrs,
                mins,
                secs
            )

            mins > 0 -> txt(
                R.string.download_time_left_min_sec_format,
                mins,
                secs
            )

            secs > 0 -> txt(
                R.string.download_time_left_sec_format,
                secs
            )

            else -> null
        }
        return timeFormated?.asString(context) ?: ""
    }

    // Audit-8 #4: this used to launch the download in a fresh
    // detached ioSafe scope and return immediately, so the
    // caller's job handle (EpisodeDownloadInstance.
    // subtitleDownloadJob, cancelled on stop/delete) controlled
    // nothing — an in-flight subtitle download ran to
    // completion and re-created the subtitle file AFTER
    // cleanup had deleted it. As a suspend function the
    // download is a child of the caller's job and dies with it.
    internal suspend fun downloadSubtitle(
        context: Context?,
        link: ExtractorSubtitleLink,
        fileName: String,
        folder: String
    ) {
        val ctx = context ?: return
        // Fork fix (audit #21): link.name comes from the
        // provider; sanitize it before it becomes a file name.
        // Audit-30 B2: fileName and the sanitized link name
        // are each capped at 200 bytes separately, so the
        // combined subtitle name could reach ~400 bytes and
        // file creation failed outright on long titles. Keep
        // the video-name prefix exact (the player matches
        // subtitles by it) and trim the language suffix to
        // fit a 240-byte total including the extension.
        val subtitleSuffix = DownloadFileManagement.sanitizeFilename(link.name)
        // Fork fix (audit #20): keep the real subtitle format
        // from the URL; ASS/TTML used to be saved as .vtt and
        // then failed to parse in the player.
        // Audit-30 B2 (bundel Rendah): a fragment after the
        // extension ("…/sub.srt#t=1") made the extension
        // unrecognizable and the file was saved as .vtt.
        val extension = link.url.substringBefore('?').substringBefore('#')
            .substringAfterLast('.', "")
            .lowercase()
            .takeIf { it in setOf("srt", "vtt", "ass", "ssa", "ttml") } ?: "vtt"
        val suffixBudget = (240 - extension.length - 1 -
            fileName.toByteArray(Charsets.UTF_8).size - 1).coerceAtLeast(0)
        val trimmedSuffix = buildString {
            var bytes = 0
            var i = 0
            while (i < subtitleSuffix.length) {
                val cp = subtitleSuffix.codePointAt(i)
                val n = when {
                    cp < 0x80 -> 1
                    cp < 0x800 -> 2
                    cp < 0x10000 -> 3
                    else -> 4
                }
                if (bytes + n > suffixBudget) break
                appendCodePoint(cp)
                bytes += n
                i += Character.charCount(cp)
            }
        }.trim()
        val subtitleName = if (trimmedSuffix.isEmpty()) {
            fileName
        } else {
            "$fileName $trimmedSuffix"
        }

        // Audit-25 #18: downloadThing with tryResume=false
        // deletes the existing subtitle file before the new
        // download starts, so a failed re-download destroyed
        // the previously good subtitle. Keep a copy (subtitles
        // are small; cap the backup) and restore it when the
        // new download does not succeed. Cancellation is not
        // restored: it means stop/delete, whose cleanup owns
        // removing the subtitle.
        val existingFile = safe {
            ctx.getBasePath().first
                ?.gotoDirectory(folder, createMissingDirectories = false)
                ?.findFile("$subtitleName.$extension")
        }
        val backup = safe {
            val uri = existingFile?.uri() ?: return@safe null
            val length = existingFile.lengthOrThrow()
            if (length <= 0 || length > 5_000_000L) return@safe null
            ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }

        // Audit-29 B#16: downloadThing can throw (setupStream
        // IOException) after deleting the old subtitle — the
        // restore below only ran on a returned failure status.
        val status = try {
            VideoDownloadManager.downloadThing(
            ctx,
            link,
            subtitleName,
            folder,
            extension,
            false,
            null, createNotificationCallback = {},
            // Audit-5 #29: subtitles used the default
            // minimumSize of 100 bytes, so a legitimately
            // tiny subtitle (a one-cue forced track can be
            // ~50 bytes) was deleted and reported invalid.
            // Any non-empty file is a valid subtitle.
            minimumSize = 1,
            // Audit-27: subtitles are text; 10 MiB is far
            // above any real track (the backup above caps at
            // 5 MB) and stops a wrong-URL blob filling disk.
            maximumSize = 10L * 1024 * 1024
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            logError(t)
            null
        }

        // Audit-29 B#16: a stopped download means delete/stop
        // cleanup owns the subtitle — restoring would resurrect
        // it after the user deleted the episode.
        if (status?.success != true && status?.stopped != true && backup != null) {
            safe {
                val dir = ctx.getBasePath().first
                    ?.gotoDirectory(folder, createMissingDirectories = true)
                val file = dir?.findFile("$subtitleName.$extension")
                    ?: dir?.createFileOrThrow("$subtitleName.$extension")
                file?.openOutputStreamOrThrow(false)?.use { it.write(backup) }
            }
        }
    }

    // Audit-16 #11: in-flight single-subtitle downloads by
    // episode id. This entry point used to discard the job
    // handle entirely — nothing could stop it, so deleting
    // the episode mid-flight let the subtitle write its file
    // back after the delete had cleaned it up.
    // Audit-17 #7: a SET of jobs per episode — one slot per
    // episode orphaned the first job when a second subtitle
    // (another language) was started for the same episode:
    // the delete-cancel then missed it and its file still
    // resurrected after the delete.
    private val singleSubtitleJobs = mutableMapOf<Int, MutableSet<Job>>()

    /** Cancels in-flight single-subtitle downloads (episode deleted). */
    fun cancelSingleSubtitleDownload(episodeId: Int) {
        synchronized(singleSubtitleJobs) {
            singleSubtitleJobs.remove(episodeId)
        }?.forEach { it.cancel() }
    }

    // Audit-25 #18: the episode subtitle job used to live
    // only in EpisodeDownloadInstance.subtitleDownloadJob.
    // Once the video finished, the instance was filtered out
    // of downloadInstances while its subtitle job could still
    // run — deleting the episode then cancelled nothing and
    // the subtitle wrote itself back. Every subtitle job is
    // registered here by episode id so delete/stop can cancel
    // it regardless of the instance's lifetime. The job waits
    // for its registration (Audit-20 #6) and aborts if a
    // cancel removed it in the meantime.
    internal fun launchRegisteredSubtitleJob(
        episodeId: Int,
        block: suspend () -> Unit
    ): Job {
        val registration = kotlinx.coroutines.CompletableDeferred<Job>()
        val job = ioSafe {
            val self = registration.await()
            val stillRegistered = synchronized(singleSubtitleJobs) {
                singleSubtitleJobs[episodeId]?.contains(self) == true
            }
            if (!stillRegistered) return@ioSafe
            block()
        }
        synchronized(singleSubtitleJobs) {
            singleSubtitleJobs.getOrPut(episodeId) { mutableSetOf() }.add(job)
        }
        registration.complete(job)
        job.invokeOnCompletion {
            synchronized(singleSubtitleJobs) {
                val jobs = singleSubtitleJobs[episodeId]
                jobs?.remove(job)
                if (jobs?.isEmpty() == true) {
                    singleSubtitleJobs.remove(episodeId)
                }
            }
        }
        return job
    }

    fun downloadSubtitle(
        context: Context?,
        link: SubtitleData,
        meta: DownloadObjects.DownloadEpisodeMetadata,
    ) {
        // Fire-and-forget entry point (single-subtitle action in
        // the result UI): the launch lives HERE now that the
        // worker above is a suspend function (Audit-8 #4).
        context?.let { ctx ->
            val fileName = getFileName(ctx, meta)
            // Audit-28 #2: a subtitle for an already-downloaded
            // episode belongs beside that file — its stored
            // relativePath (which may be a pre-id title folder),
            // not a recomputed folder the player never scans.
            // Otherwise the stable-id folder, matching the video
            // path in DownloadManager.
            val folder = ctx.getKey<DownloadObjects.DownloadedFileInfo>(
                VideoDownloadManager.KEY_DOWNLOAD_INFO,
                meta.id.toString(),
                null
            )?.relativePath?.takeIf { it.isNotBlank() }
                ?: getFolder(meta.type ?: return, meta.parentId)
            launchRegisteredSubtitleJob(meta.id) {
                downloadSubtitle(
                    ctx,
                    ExtractorSubtitleLink(link.name, link.url, "", link.headers),
                    fileName,
                    folder
                )
            }
        }
    }


    /** Helper function to make sure duplicate attributes don't get overridden or inserted without lowercase cmp
     * example: map("a" to 1) appendAndDontOverride map("A" to 2, "a" to 3, "c" to 4) = map("a" to 1, "c" to 4)
     * */
    internal fun <V> Map<String, V>.appendAndDontOverride(rhs: Map<String, V>): Map<String, V> {
        val out = this.toMutableMap()
        // Audit-29 B#8: the seen-set was frozen at the LHS keys,
        // so an RHS carrying both "Referer" and "referer" (or
        // any case pair) inserted BOTH as duplicate headers.
        val current = this.keys.mapTo(mutableSetOf()) { it.lowercase() }
        for ((key, value) in rhs) {
            if (!current.add(key.lowercase())) continue
            out[key] = value
        }
        return out
    }

    internal fun List<Job>.cancel() {
        forEach { job ->
            try {
                job.cancel()
            } catch (t: Throwable) {
                logError(t)
            }
        }
    }

    internal suspend fun List<Job>.join() {
        forEach { job ->
            try {
                job.join()
            } catch (t: CancellationException) {
                // Audit-13 #15: join() never throws the CHILD's
                // exception — a CancellationException here is
                // the CALLER's own cancellation, and swallowing
                // it let cancelled download scopes run their
                // completion logic anyway.
                throw t
            } catch (t: Throwable) {
                logError(t)
            }
        }
    }
}