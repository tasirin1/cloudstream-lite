package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.fasterxml.jackson.annotation.JsonProperty
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

open class Blogger : ExtractorApi() {
    override val name = "Blogger"
    override val mainUrl = "https://www.blogger.com"
    override val requiresReferer = false

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink> {
        val sources = mutableListOf<ExtractorLink>()
        with(app.get(url).document) {
            this.select("script").filter {
                it.data().contains("\"streams\":[")
            }.take(32).map { script ->
                if (script.data().contains("\"streams\":[")) {
                    val parsed = extractBalancedCandidates(
                        script.data().substringAfter("\"streams\":"), '[', ']'
                    ).firstNotNullOfOrNull {
                        tryParseJson<List<ResponseSource>>(it)
                    } ?: return@map
                    parsed.mapNotNull { source ->
                        source.playUrl?.takeIf {
                            it.isNotBlank() &&
                                com.lagradost.cloudstream3.extractors.helper
                                    .isPublicHttpUrl(it)
                        }?.let { playUrl -> source to playUrl }
                    }.take(32).map { (it, playUrl) ->
                        sources.add(
                            newExtractorLink(
                                name,
                                name,
                                playUrl,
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
    private data class ResponseSource(
        @JsonProperty("play_url") @SerialName("play_url") val playUrl: String? = null,
        @JsonProperty("format_id") @SerialName("format_id") val formatId: Int? = null,
    )
}
