package com.lagradost.cloudstream3.ui.player

import android.util.Log
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.APIHolder.unixTime
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class Cache(
    val linkCache: MutableSet<ExtractorLink>,
    val subtitleCache: MutableSet<SubtitleData>,
    /** When it was last updated */
    var lastCachedTimestamp: Long = unixTime,
    /** If it has fully loaded */
    var saturated: Boolean,
)

class RepoLinkGenerator(
    episodes: List<ResultEpisode>,
    val page: LoadResponse? = null,
) : VideoGenerator<ResultEpisode>(episodes) {
    companion object {
        const val TAG = "RepoLink"
        val cache: HashMap<Pair<String, Int>, Cache> =
            hashMapOf()

        // Audit-26 #43: one in-flight generateLinks per episode.
        // Concurrent callers (preload + play, result + player)
        // used to both miss the saturated cache and both hit the
        // provider. The second caller now waits, then replays
        // the filled cache.
        // Audit-29 A#6: refcounted — the plain mutex map was
        // never cleaned, leaking one entry per episode ever
        // opened for the process lifetime. Removing on unlock
        // alone would race a queued waiter (a new caller could
        // mint a second mutex and run concurrently), so the
        // entry dies only when the last user leaves.
        private class InFlight(val mutex: Mutex = Mutex(), var refs: Int = 0)

        // Audit-30 A#6: dedup keys used to be type|quality|url
        // for links and bare url for subtitles, so a second
        // mirror of the same URL carrying the auth headers /
        // referer that make it play — or the same subtitle
        // URL in another language — was silently dropped.
        // PlayerGeneratorViewModel's dedup already keys on
        // headers+referer; match it here.
        private fun headersKey(headers: Map<String, String>): String =
            headers.entries
                .map { it.key.lowercase() to it.value }
                .sortedBy { it.first }
                .joinToString("\u0001") { "${it.first}=${it.second}" }

        private fun linkKey(link: ExtractorLink): String =
            "${link.type}|${link.quality}|${link.url}|" +
                "${link.referer}|${headersKey(link.headers)}"

        private fun subtitleKey(sub: SubtitleData): String =
            "${sub.url}|${sub.languageCode}|${sub.originalName}|" +
                headersKey(sub.headers)
        private val inFlight = ConcurrentHashMap<Pair<String, Int>, InFlight>()
    }

    override val hasCache = true
    override val canSkipLoading = true
    override fun getId(index: Int): Int? = videos.getOrNull(index)?.id

    // this is a simple array that is used to instantly load links if they are already loaded

    @Throws
    override suspend fun generateLinks(
        clearCache: Boolean,
        sourceTypes: Set<ExtractorLinkType>,
        callback: (Pair<ExtractorLink?, ExtractorUri?>) -> Unit,
        subtitleCallback: (SubtitleData) -> Unit,
        offset: Int,
    ): Boolean {
        val current = videos.getOrNull(offset) ?: return false
        val key = current.apiName to current.id
        val holder = synchronized(inFlight) {
            inFlight.getOrPut(key) { InFlight() }.also { it.refs++ }
        }
        try {
            return holder.mutex.withLock {
                generateLinksLocked(clearCache, sourceTypes, callback, subtitleCallback, current)
            }
        } finally {
            synchronized(inFlight) {
                if (--holder.refs <= 0) inFlight.remove(key, holder)
            }
        }
    }

    private suspend fun generateLinksLocked(
        clearCache: Boolean,
        sourceTypes: Set<ExtractorLinkType>,
        callback: (Pair<ExtractorLink?, ExtractorUri?>) -> Unit,
        subtitleCallback: (SubtitleData) -> Unit,
        current: ResultEpisode,
    ): Boolean {

        val currentCache = synchronized(cache) {
            // Audit-5 #7: evict entries past the 20-minute
            // staleness window. The map used to grow forever —
            // the staleness check only ran when the SAME episode
            // was loaded again, so entries for episodes never
            // revisited were never dropped.
            cache.entries.removeIf {
                unixTime - it.value.lastCachedTimestamp > 60 * 20
            }
            // Audit-30 A#14: within the 20-minute window the
            // episode map itself was unbounded — browsing many
            // episodes retained every link/subtitle set. Keep
            // the 64 most recent episodes.
            while (cache.size > 64) {
                val oldest = cache.entries
                    .filter { it.key != (current.apiName to current.id) }
                    .minByOrNull { it.value.lastCachedTimestamp }
                    ?: break
                cache.remove(oldest.key)
            }
            cache[current.apiName to current.id] ?: Cache(
                mutableSetOf(),
                mutableSetOf(),
                unixTime,
                false
            ).also {
                cache[current.apiName to current.id] = it
            }
        }

        // These act as a general filter to prevent duplication of links or names
        // Avoid any possible ConcurrentModificationException
        val currentLinksUrls = ConcurrentHashMap.newKeySet<String>()
        val currentSubsUrls = ConcurrentHashMap.newKeySet<String>()
        // Use atomics as otherwise we get race conditions when incrementing, while rare it did actually happen!
        val lastCountedSuffix = ConcurrentHashMap<String, AtomicInteger>()

        // Audit-26 #43: snapshot under the lock, invoke callbacks
        // OUTSIDE it — a slow/re-entrant consumer used to block
        // every other thread touching this cache.
        val replayLinks: List<ExtractorLink>
        val replaySubs: List<SubtitleData>
        val wasSaturated: Boolean
        synchronized(currentCache) {
            val outdatedCache =
                unixTime - currentCache.lastCachedTimestamp > 60 * 20 // 20 minutes

            if (outdatedCache || clearCache) {
                currentCache.linkCache.clear()
                currentCache.subtitleCache.clear()
                currentCache.saturated = false
            } else if (currentCache.linkCache.isNotEmpty()) {
                Log.d(
                    TAG,
                    "Resumed previous loading from ${unixTime - currentCache.lastCachedTimestamp}s ago"
                )
            }

            replayLinks = currentCache.linkCache.toList()
            replaySubs = currentCache.subtitleCache.toList()
            wasSaturated = currentCache.saturated
        }

        replayLinks.forEach { link ->
            currentLinksUrls.add(linkKey(link))
            if (sourceTypes.contains(link.type)) {
                callback(link to null)
            }
        }
        replaySubs.forEach { sub ->
            currentSubsUrls.add(subtitleKey(sub))
            lastCountedSuffix.getOrPut(sub.originalName) { AtomicInteger(0) }.incrementAndGet()
            subtitleCallback(sub)
        }

        // this stops all execution if links are cached
        // no extra get requests
        if (wasSaturated) {
            return true
        }

        val result = APIRepository(
            getApiFromNameNull(current.apiName) ?: throw Exception("This provider does not exist")
        ).loadLinks(
            current.data,
            subtitleCallback = { file ->
                Log.d(TAG, "Loaded SubtitleFile: ${file.lang}")
                val correctFile = PlayerSubtitleHelper.getSubtitleData(file)
                // Decode the name BEFORE the dedup key: cached
                // subtitles are replayed under their decoded
                // name, so keying on the raw name would let a
                // re-emitted subtitle in as a duplicate.
                // Audit-30 A#14: a provider emitting subtitles
                // without bound grew the cache (and dedup set)
                // for the whole window. Real episodes carry a
                // handful; 256 is generous.
                if (synchronized(currentCache) {
                        currentCache.subtitleCache.size >= 256
                    }
                ) return@loadLinks
                val nameDecoded = correctFile.originalName.html().toString()
                    .trim() // `%3Ch1%3Esub%20name…` → `<h1>sub name…` → `sub name…`
                if (correctFile.url.isBlank() ||
                    !currentSubsUrls.add(
                        subtitleKey(correctFile.copy(originalName = nameDecoded))
                    )
                ) {
                    return@loadLinks
                }

                // this part makes sure that all names are unique for UX
                val suffixCount =
                    lastCountedSuffix.getOrPut(nameDecoded) { AtomicInteger(0) }.incrementAndGet()

                val updatedFile =
                    correctFile.copy(originalName = nameDecoded, nameSuffix = "$suffixCount")

                val added = synchronized(currentCache) {
                    currentCache.subtitleCache.add(updatedFile).also { added ->
                        if (added) currentCache.lastCachedTimestamp = unixTime
                    }
                }
                if (added) subtitleCallback(updatedFile)
            },
            callback = { link ->
                // Audit-30 A#14: same bound for links.
                if (synchronized(currentCache) {
                        currentCache.linkCache.size >= 512
                    }
                ) return@loadLinks
                Log.d(TAG, "Loaded ExtractorLink: ${link.name} (${link.type})")
                if (link.url.isBlank() ||
                    !currentLinksUrls.add(linkKey(link))
                ) {
                    return@loadLinks
                }

                val added = synchronized(currentCache) {
                    currentCache.linkCache.add(link).also { added ->
                        if (added) currentCache.lastCachedTimestamp = unixTime
                    }
                }
                if (added && sourceTypes.contains(link.type)) {
                    callback(Pair(link, null))
                }
            }
        )

        synchronized(currentCache) {
            // Audit-13 #2: `result` was never consulted — a
            // loadLinks that emitted one link and then FAILED
            // still marked the cache saturated, so the partial
            // source list was served as complete for the whole
            // cache lifetime (20 min) with no retry. Only a
            // successful load may saturate.
            currentCache.saturated = result && currentCache.linkCache.isNotEmpty()
            currentCache.lastCachedTimestamp = unixTime
        }

        return result
    }
}