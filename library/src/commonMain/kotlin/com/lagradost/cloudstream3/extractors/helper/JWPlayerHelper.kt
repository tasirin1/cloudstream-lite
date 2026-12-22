package com.lagradost.cloudstream3.extractors.helper

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.INFER_TYPE
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.collections.orEmpty

// Audit-3 #46: constant regexes hoisted out of function bodies;
// they were recompiled on every call.
private val hoistedRegex3 = Regex("""[:=]\s*\"([^\"\s]+(\.m3u8|master\.txt)[^\"\s]*)""")

/**
 * Audit-23 #8: linear replacement for the old
 * `"?sources"?:\s*(\[.*?\])` regex. On a one-line script with
 * many `sources:[` and no closing `]`, every match attempt
 * rescanned to end-of-line — quadratic CPU in a regex engine
 * that neither timeouts nor cancellation can interrupt, in a
 * helper shared by many extractors. This scans for the key,
 * the colon and the opening bracket, then walks to the
 * matching close bracket counting nesting and skipping
 * quoted strings. Bounded matches and array size.
 */
private fun findKeyArrays(script: String, key: String): List<String> {
    val results = mutableListOf<String>()
    var from = 0
    while (results.size < 64) {
        val keyAt = script.indexOf(key, from)
        if (keyAt < 0) break
        // Audit-24 #38: decoy key inside a longer identifier
        // (mysources:) is not the key.
        if (keyAt > 0 && (script[keyAt - 1].isLetterOrDigit() ||
                script[keyAt - 1] == '_' || script[keyAt - 1] == '$')
        ) {
            from = keyAt + key.length
            continue
        }
        var i = keyAt + key.length
        // optional closing quote, whitespace, colon, whitespace
        if (i < script.length && script[i] == '"') i++
        while (i < script.length && script[i].isWhitespace()) i++
        if (i >= script.length || script[i] != ':') {
            from = keyAt + key.length
            continue
        }
        i++
        while (i < script.length && script[i].isWhitespace()) i++
        if (i >= script.length || script[i] != '[') {
            from = keyAt + key.length
            continue
        }
        val start = i
        var depth = 0
        var quote: Char? = null
        var end = -1
        while (i < script.length && i - start <= 1_000_000) {
            val c = script[i]
            val q = quote
            if (q != null) {
                if (c == '\\') i++
                else if (c == q) quote = null
                // Audit-24 #38: a stray apostrophe must not
                // swallow the rest of the script as a string.
                else if (c == '\n') quote = null
            } else when (c) {
                '"', '\'' -> quote = c
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) {
                        end = i
                        break
                    }
                }
            }
            i++
        }
        if (end < 0) break
        results.add(script.substring(start, end + 1))
        from = end + 1
    }
    return results
}


object JwPlayerHelper {
    private val m3u8Regex = hoistedRegex3
    private val addMarksRegexes = HashMap<String, Regex>()

    /**
     * Get stream links the "sources" attribute inside a JWPlayer script, e.g.
     *
     * ```js
     * <script>
     * jwplayer("vplayer").setup({
     *     sources: [{
     *         file: "https://example.com/master.m3u8",
     *     }],
     *     tracks: [{
     *         file: "https://example.com/subtitles.vtt",
     *         kind: "captions",
     *         label: "en",
     *     }],
     * }
     * ```
     *
     *  @param script The content of a HTML <script> tag containing the jwplayer code.
     *  @return whether any extractor or subtitle link was found
     */
    suspend fun extractStreamLinks(
        script: String,
        sourceName: String,
        mainUrl: String,
        callback: (ExtractorLink) -> Unit,
        subtitleCallback: (SubtitleFile) -> Unit,
        headers: Map<String, String> = mapOf(),
    ): Boolean {
        // Audit-23 #47: cap sources/tracks fetched per script.
        val sourceMatches = findKeyArrays(script, "sources").flatMap { array ->
            val match = array.addMarks("file", "label", "type")
            tryParseJson<List<Source>>(match).orEmpty().take(32)
        }

        // Audit-26 #56: the same source repeated across
        // sources arrays was fetched/emitted repeatedly.
        var extractedLinks = sourceMatches
            .filter { !it.file.isNullOrBlank() }
            .distinctBy { it.file!!.trim() }
            .take(32).flatMap { link ->
            // Audit-24 #38: resolve + public guard — blank,
            // javascript:, data: and private-IP files were
            // published (and fetched for m3u8) as-is.
            val cleanUrl = resolvePublicHttpUrl(
                link.file!!.replace("\\/", "/"), mainUrl
            ) ?: return@flatMap emptyList()
            if (cleanUrl.contains(".m3u8") || cleanUrl.contains(".txt")) {
                try {
                    M3u8Helper.generateM3u8(
                        source = sourceName,
                        streamUrl = cleanUrl,
                        referer = mainUrl,
                        headers = headers,
                    )
                } catch (e: CancellationException) {
                    // Audit-13 #32: cancellation is not a source
                    // failure — rethrow instead of swallowing it
                    // into an empty list and fetching every
                    // remaining source for a dead load.
                    throw e
                } catch (e: Exception) {
                    Log.d("JW_PLAYER_HELPER", "Error generating M3U8 links: ${e::class.simpleName}")
                    emptyList()
                }
            } else {
                listOf(
                    newExtractorLink(
                        source = sourceName,
                        name = sourceName,
                        url = cleanUrl,
                    ) {
                        // Audit-25 #42: bare `url` here was
                        // the link's own URL, not the page.
                        this.referer = mainUrl
                        this.headers = headers
                    }
                )
            }
        }

        /**
         * Fallback to searching for HLS streams, e.g.
         *
         * ```js
         * var links = {
         *     "hls2": "https://mmmmmmmmmm.qqqqqqqqqqqq.com/hls2/01/00000/ggggggggg_l/master.m3u8?t=##################&s=123456",
         *     "hls3": "https://mmmmmmmmmm.qqqqqqqqqqqq.space/#########/hls3/01/00000/ggggggggg_l/master.txt",
         *     "hls4": "/stream/zzzzzzzzzzzzzzz/hhhhhhhhhhh/123456789/123456/master.m3u8",
         * };
         *
         * jwplayer("vplayer").setup({
         *     sources: [{
         *         file: links.hls4 || links.hls3 || links.hls2,
         *         type: "hls",
         *     }],
         * });
         * ```
         */
        if (extractedLinks.isEmpty()) {
            extractedLinks = m3u8Regex.findAll(script).distinctBy { it.groupValues[1] }.take(32).toList().mapNotNull { match ->
                val cleanUrl = resolvePublicHttpUrl(
                    match.groupValues[1].replace("\\/", "/"), mainUrl
                ) ?: return@mapNotNull null
                val isM3u8 = cleanUrl.contains(".m3u8") || cleanUrl.contains(".txt")
                newExtractorLink(
                    source = sourceName,
                    name = sourceName,
                    url = cleanUrl,
                    type = if (isM3u8) ExtractorLinkType.M3U8 else INFER_TYPE,
                ) {
                    this.referer = mainUrl
                    this.headers = headers
                }
            }
        }

        val tracksMatches = findKeyArrays(script, "tracks").take(32).flatMap { array ->
            val match = array.addMarks("file", "kind", "label")
            tryParseJson<List<Track>>(match).orEmpty().take(32)
        }

        val subtitleFiles = tracksMatches.filter {
            (it.kind.orEmpty().contains("caption") || it.kind.orEmpty()
                .contains("subtitle")) && !it.file.isNullOrBlank() && it.label != null
        }.take(32).mapNotNull {
            val subUrl = resolvePublicHttpUrl(it.file, mainUrl)
                ?: return@mapNotNull null
            newSubtitleFile(
                lang = it.label!!,
                url = subUrl,
            )
        }

        extractedLinks = extractedLinks.distinctBy { it.url to it.quality }
        extractedLinks.forEach { callback.invoke(it) }
        // Audit-30 (Rendah): same URL under two language
        // labels is two subtitles, not a duplicate.
        subtitleFiles.distinctBy { it.url to it.lang }
            .forEach { subtitleCallback.invoke(it) }
        // Audit-23 #45: report what was actually emitted, not
        // whether a sources array existed — callers skip their
        // WebView fallback on true, so a sources match whose
        // links all failed suppressed the fallback with zero
        // links published.
        // Audit-24 #16: subtitles alone must not report
        // success — callers skip their video fallback on true.
        return extractedLinks.isNotEmpty()
    }

    fun canParseJwScript(script: String): Boolean {
        return findKeyArrays(script, "sources").isNotEmpty()
    }

    private fun String.addMarks(vararg strings: String): String {
        // Audit-7 #18: only quote the word where it appears as
        // an object KEY (after '{' or ',', before ':'). The old
        // pattern replaced the bare word EVERYWHERE in the JSON
        // text, including inside string values — a video URL
        // containing /file/ or /label/ was rewritten to
        // /"file"/ and the whole source list failed to parse.
        // Audit-30 (Rendah): patterns compiled per call.
        return strings.fold(this) { accumulator, str ->
            accumulator.replace(
                addMarksRegexes.getOrPut(str) {
                    Regex("([{,]\\s*)\"?$str\"?(\\s*:)")
                },
                "$1\"$str\"$2"
            )
        }
    }

    @Serializable
    private data class Source(
        @JsonProperty("file") @SerialName("file") val file: String? = null,
        @JsonProperty("label") @SerialName("label") val label: String?,
        @JsonProperty("type") @SerialName("type") val type: String?,
    )

    @Serializable
    data class Track(
        @JsonProperty("file") @SerialName("file") val file: String? = null,
        @JsonProperty("label") @SerialName("label") val label: String? = null,
        @JsonProperty("kind") @SerialName("kind") val kind: String? = null,
    )
}
