package com.lagradost.cloudstream3.extractors

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64Decode
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

// Audit-3 #46: constant regexes hoisted out of function bodies;
// they were recompiled on every call.
private val hoistedRegex1 = Regex("/(\\d+p)\\.")


open class GUpload: ExtractorApi() {
    override val name: String = "GUpload"
    override val mainUrl: String = "https://gupload.xyz"
    override val requiresReferer: Boolean = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val response = app.get(url, referer = referer).text

        val playerConfig = extractBalancedCandidates(
            response.substringAfter("const config = "), '{', '}'
        ).firstNotNullOfOrNull { tryParseJson<VideoInfo>(it) } ?: return
        val videoUrl = playerConfig.videoUrl?.takeIf { it.isNotBlank() } ?: return

        callback.invoke(
            newExtractorLink(
                source = name,
                name = name,
                url = videoUrl,
            ) {
                hoistedRegex1.find(videoUrl)?.groupValues?.get(1)?.let {
                    quality = getQualityFromName(it)
                }
            }
        )
    }


    // Audit-23 #46: extract the balanced JSON value starting
    // at the first opener, respecting string literals — the
    // old substringBefore(";")/("]") cut inside titles/URLs.
    // Audit-24 #19: every opener position is a candidate —
    // the first "{" may belong to unrelated text, and
    // single-quoted strings must not skew the depth count.
    private fun extractBalancedCandidates(
        text: String, open: Char, close: Char
    ): List<String> {
        val results = mutableListOf<String>()
        var from = 0
        while (results.size < 8) {
            val start = text.indexOf(open, from)
            if (start < 0) break
            var depth = 0
            var quote: Char? = null
            var escaped = false
            var end = -1
            for (i in start until text.length) {
                val c = text[i]
                val q = quote
                if (q != null) {
                    if (escaped) escaped = false
                    else if (c == '\\') escaped = true
                    else if (c == q) quote = null
                } else when (c) {
                    '"', '\'' -> quote = c
                    open -> depth++
                    close -> {
                        depth--
                        if (depth == 0) {
                            end = i
                            break
                        }
                    }
                }
            }
            if (end < 0) break
            results.add(text.substring(start, end + 1))
            from = end + 1
        }
        return results
    }

    @Serializable
    private data class VideoInfo(
        @JsonProperty("videoUrl") @SerialName("videoUrl") val videoUrl: String? = null,
        @JsonProperty("posterUrl") @SerialName("posterUrl") val posterUrl: String? = null,
        @JsonProperty("videoId") @SerialName("videoId") val videoId: String? = null,
        @JsonProperty("primaryColor") @SerialName("primaryColor") val primaryColor: String? = null,
        @JsonProperty("audioTracks") @SerialName("audioTracks") val audioTracks: List<JsonElement> = emptyList(),
        @JsonProperty("subtitleTracks") @SerialName("subtitleTracks") val subtitleTracks: List<JsonElement> = emptyList(),
        @JsonProperty("vastFallbackList") @SerialName("vastFallbackList") val vastFallbackList: List<String> = emptyList(),
        @JsonProperty("videoOwnerId") @SerialName("videoOwnerId") val videoOwnerId: Long = 0,
    )
}
