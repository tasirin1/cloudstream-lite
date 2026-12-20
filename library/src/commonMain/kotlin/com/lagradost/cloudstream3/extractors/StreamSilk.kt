package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.extractors.helper.resolvePublicHttpUrl
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*

// Audit-3 #46: constant regexes hoisted out of function bodies;
// they were recompiled on every call.
private val hoistedRegex1 = Regex("var urlPlay =\\s*\"(.*?m3u8.*?)\"")


open class StreamSilk : ExtractorApi() {
    override val name = "StreamSilk"
    override val mainUrl = "https://streamsilk.com"
    override val requiresReferer = true
    private val srcRegex = hoistedRegex1

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val response = app.get(url, headers = mapOf("Accept" to "*/*"))
        // Audit-23 #45: the first script containing the marker
        // may be a decoy/analytics block; try each candidate
        // until one yields a link.
        for (scriptElement in response.document.select("script")
            .filter { it.html().contains("h,u,n,t,e,r") }.take(32)) {
            val hunted = scriptElement.html()
            if (!hunted.contains("h,u,n,t,e,r")) continue
            val script = try {
                JsHunter(hunted).dehunt()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Error) { throw e } catch (_: Throwable) {
                null
            } ?: continue
            val link = resolvePublicHttpUrl(
                srcRegex.find(script)?.groupValues?.get(1), mainUrl
            ) ?: continue
            val headers = mapOf(
                "Origin" to mainUrl,
                "Referer" to "$mainUrl/",
                "User-Agent" to USER_AGENT,
            )
            val links = try {
                M3u8Helper.generateM3u8(
                    name,
                    link,
                    "$mainUrl/",
                    headers = headers
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Error) { throw e } catch (_: Throwable) {
                emptyList()
            }
            if (links.isNotEmpty()) {
                links.forEach(callback)
                return
            }
        }
    }
}