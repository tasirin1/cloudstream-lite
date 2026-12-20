package com.lagradost.cloudstream3.extractors

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.helper.JwPlayerHelper
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.getPacked
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import com.lagradost.cloudstream3.extractors.helper.isPublicHttpUrl

open class Jeniusplay : ExtractorApi() {
    override val name = "Jeniusplay"
    override val mainUrl = "https://jeniusplay.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val document = app.get(url, referer = "$mainUrl/").document
        val hash = url.split("/").last().substringAfter("data=")
        val m3uLink = app.post(
            url = "$mainUrl/player/index.php?data=$hash&do=getVideo",
            data = mapOf("hash" to hash, "r" to "$referer"),
            referer = url,
            headers = mapOf("X-Requested-With" to "XMLHttpRequest"),
        ).parsedSafe<ResponseSource>()?.videoSource // Audit-24 #20: packed fallback below must still run

        // Audit-23 #43: a blank/dead videoSource threw before
        // the packed-script extraction ever ran.
        if (!m3uLink.isNullOrBlank() && isPublicHttpUrl(m3uLink)) { // Audit-24 #5
            try {
                M3u8Helper.generateM3u8(
                    this.name,
                    m3uLink,
                    url,
                ).forEach(callback)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Error) { throw e } catch (_: Throwable) {
                // fall through to packed scripts
            }
        }
        document.select("script").filter { getPacked(it.data()) != null }
            .take(32).map { script ->
            if (getPacked(script.data()) != null) {
                try {
                    val unpacked = getAndUnpack(script.data())
                    JwPlayerHelper.extractStreamLinks(unpacked, name, mainUrl, callback, subtitleCallback)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Error) { throw e } catch (_: Throwable) {
                    // one bad script must not kill the rest
                }
            }
        }
    }

    @Serializable
    data class ResponseSource(
        @JsonProperty("hls") @SerialName("hls") val hls: Boolean? = null,
        @JsonProperty("videoSource") @SerialName("videoSource") val videoSource: String? = null,
        @JsonProperty("securedLink") @SerialName("securedLink") val securedLink: String? = null,
    )
}
