package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.fasterxml.jackson.annotation.JsonProperty
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

open class StreamEmbed : ExtractorApi() {
    override val name = "StreamEmbed"
    override val mainUrl = "https://watch.gxplayer.xyz"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val video = extractBalancedCandidates(
            app.get(url, referer = mainUrl).text.substringAfter("var video = "),
            '{', '}'
        ).firstNotNullOfOrNull { tryParseJson<Details>(it) } ?: return // Audit-7 #44
        if (video.uid.isNullOrBlank() || video.md5.isNullOrBlank() ||
            video.id.isNullOrBlank()
        ) return
        M3u8Helper.generateM3u8(
            this.name,
            "$mainUrl/m3u8/${video.uid}/${video.md5}/master.txt?s=1&id=${video.id}&cache=${video.status}",
            referer = "$mainUrl/",
        ).forEach(callback)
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
    private data class Details(
        @JsonProperty("id") @SerialName("id") val id: String? = null,
        @JsonProperty("uid") @SerialName("uid") val uid: String? = null,
        @JsonProperty("slug") @SerialName("slug") val slug: String? = null,
        @JsonProperty("title") @SerialName("title") val title: String? = null,
        @JsonProperty("quality") @SerialName("quality") val quality: String? = null,
        @JsonProperty("type") @SerialName("type") val type: String? = null,
        @JsonProperty("status") @SerialName("status") val status: String? = null,
        @JsonProperty("md5") @SerialName("md5") val md5: String? = null,
    )
}
