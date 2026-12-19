package com.lagradost.cloudstream3.extractors

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper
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
        val jsonString = extractBalanced(
            app.get(url, referer = mainUrl).text.substringAfter("var video = "),
            '{', '}'
        ) ?: return
        val video = tryParseJson<Details>(jsonString) ?: return // Audit-7 #44
        M3u8Helper.generateM3u8(
            this.name,
            "$mainUrl/m3u8/${video.uid}/${video.md5}/master.txt?s=1&id=${video.id}&cache=${video.status}",
            referer = "$mainUrl/",
        ).forEach(callback)
    }


    // Audit-23 #46: extract the balanced JSON value starting
    // at the first opener, respecting string literals — the
    // old substringBefore(";")/("]") cut inside titles/URLs.
    private fun extractBalanced(text: String, open: Char, close: Char): String? {
        val start = text.indexOf(open)
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
            } else when (c) {
                '"' -> inString = true
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) return text.substring(start, i + 1)
                }
            }
        }
        return null
    }

    @Serializable
    private data class Details(
        @JsonProperty("id") @SerialName("id") val id: String,
        @JsonProperty("uid") @SerialName("uid") val uid: String,
        @JsonProperty("slug") @SerialName("slug") val slug: String,
        @JsonProperty("title") @SerialName("title") val title: String,
        @JsonProperty("quality") @SerialName("quality") val quality: String,
        @JsonProperty("type") @SerialName("type") val type: String,
        @JsonProperty("status") @SerialName("status") val status: String,
        @JsonProperty("md5") @SerialName("md5") val md5: String,
    )
}
