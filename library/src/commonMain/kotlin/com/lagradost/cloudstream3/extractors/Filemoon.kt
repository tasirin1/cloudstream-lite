package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.extractors.helper.getPublic
import com.lagradost.cloudstream3.extractors.helper.isPublicHttpUrl
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.helper.JwPlayerHelper
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.M3u8Helper

// Audit-3 #46: constant regexes hoisted out of function bodies;
// they were recompiled on every call.
private val hoistedRegex1 = Regex("""(m3u8|master\.txt)""")
private val hoistedRegex2 = Regex("""(m3u8|master\.txt)""")



class FileMoon : FilemoonV2() {
    override var mainUrl = "https://filemoon.to"
    override var name = "FileMoon"
}

class FileMoonIn : FilemoonV2() {
    override var mainUrl = "https://filemoon.in"
    override var name = "FileMoon"
}

class FileMoonSx : FilemoonV2() {
    override var mainUrl = "https://filemoon.sx"
    override var name = "FileMoonSx"
}


open class FilemoonV2 : ExtractorApi() {
    override var name = "Filemoon"
    override var mainUrl = "https://filemoon.to"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val defaultHeaders = mapOf(
            "Referer" to url,
            "Sec-Fetch-Dest" to "iframe",
            "Sec-Fetch-Mode" to "navigate",
            "Sec-Fetch-Site" to "cross-site",
            "User-Agent" to "Mozilla/5.0 (X11; Linux x86_64; rv:137.0) Gecko/20100101 Firefox/137.0"
        )

        val initialResponse = app.get(url, defaultHeaders)
        // Audit-24 #18: first iframe may be an ad/about:blank/
        // non-public — pick the first usable public one so the
        // script/WebView fallbacks are not skipped by a decoy.
        // Audit-24 #40: try up to 4 iframe candidates — the
        // first usable one may still be an ad player.
        val iframeCandidates = initialResponse.document.select("iframe")
            .mapNotNull { element ->
                element.attr("src").takeIf { src ->
                    src.isNotBlank() && !src.startsWith("about:", ignoreCase = true)
                }
            }.distinct().take(4)

        suspend fun scriptFallback(): Boolean {
            val fallbackScriptData = initialResponse.document
                .selectFirst("script:containsData(function(p,a,c,k,e,d))")
                ?.data().orEmpty()
            val unpackedScript = JsUnpacker(fallbackScriptData).unpack()

            val linkFound = JwPlayerHelper.extractStreamLinks(
                unpackedScript.orEmpty(),
                name,
                mainUrl,
                callback,
                subtitleCallback,
                defaultHeaders
            )

            if (!linkFound) {
                Log.d("FilemoonV2", "No iframe and no video URL found in script fallback.")
            }
            return linkFound
        }

        fun resolveIframe(src: String): String? {
            val resolved = when {
                src.startsWith("http://", ignoreCase = true) ||
                    src.startsWith("https://", ignoreCase = true) -> src
                src.startsWith("//") -> "https:$src"
                src.startsWith("/") ->
                    url.substringBefore("/", url) + "//" +
                        url.substringAfter("//").substringBefore("/") + src
                else -> url.substringBeforeLast("/") + "/" + src
            }
            return resolved.takeIf { isPublicHttpUrl(it) }
        }

        val resolvedCandidates = iframeCandidates.mapNotNull { resolveIframe(it) }
        val iframeHeaders = defaultHeaders + ("Accept-Language" to "en-US,en;q=0.5")
        var linkFound = false
        for (candidate in resolvedCandidates) {
            val iframeResponse = getPublic(candidate, headers = iframeHeaders)
                ?: continue
            val iframeScriptData = iframeResponse.document
                .selectFirst("script:containsData(function(p,a,c,k,e,d))")
                ?.data().orEmpty()
            val unpackedScript = JsUnpacker(iframeScriptData).unpack()
            linkFound = JwPlayerHelper.extractStreamLinks(
                unpackedScript.orEmpty(),
                name,
                mainUrl,
                callback,
                subtitleCallback
            )
            if (linkFound) break
        }
        if (!linkFound) linkFound = scriptFallback()

        val resolvedIframeUrl = resolvedCandidates.firstOrNull()
        if (!linkFound && resolvedIframeUrl != null) {
            // Last-resort fallback using WebView interception
            val resolver = WebViewResolver(
                interceptUrl = hoistedRegex1,
                additionalUrls = listOf(hoistedRegex2),
                useOkhttp = false,
                timeout = 15_000L
            )

            val interceptedUrl = app.get(
                resolvedIframeUrl,
                referer = referer,
                interceptor = resolver
            ).url

            if (interceptedUrl.isNotEmpty()) {
                M3u8Helper.generateM3u8(
                    name,
                    interceptedUrl,
                    mainUrl,
                    headers = defaultHeaders
                ).forEach(callback)
            } else {
                Log.d("FilemoonV2", "No video URL intercepted in WebView fallback.")
            }
        }
    }
}
