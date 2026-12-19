package com.lagradost.cloudstream3.extractors

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

open class Blogger : ExtractorApi() {
    override val name = "Blogger"
    override val mainUrl = "https://www.blogger.com"
    override val requiresReferer = false

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink> {
        val sources = mutableListOf<ExtractorLink>()
        with(app.get(url).document) {
            this.select("script").map { script ->
                if (script.data().contains("\"streams\":[")) {
                    val data = extractBalanced(
                        script.data().substringAfter("\"streams\":"), '[', ']'
                    ) ?: return@map
                    tryParseJson<List<ResponseSource>>(data)?.map {
                        sources.add(
                            newExtractorLink(
                                name,
                                name,
                                it.playUrl,
                            ) {
                                this.referer = "https://www.youtube.com/"
                                this.quality = when (it.formatId) {
                                    18 -> 360
                                    22 -> 720
                                    else -> Qualities.Unknown.value
                                }
                            }
                        )
                    }
                }
            }
        }

        return sources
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
    private data class ResponseSource(
        @JsonProperty("play_url") @SerialName("play_url") val playUrl: String,
        @JsonProperty("format_id") @SerialName("format_id") val formatId: Int? = null,
    )
}
