package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.extractors.helper.getPublic
import com.lagradost.cloudstream3.extractors.helper.isPublicHttpUrl
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import com.lagradost.api.Log
import com.lagradost.cloudstream3.extractors.helper.JwPlayerHelper
import com.lagradost.cloudstream3.network.WebViewResolver

// Audit-3 #46: constant regexes hoisted out of function bodies;
// they were recompiled on every call.
private val hoistedRegex1 = Regex("""(m3u8|master\.txt)""")
private val hoistedRegex2 = Regex("""(m3u8|master\.txt)""")


class Multimoviesshg : Filesim() {
    override var mainUrl = "https://multimoviesshg.com"
}

class Guccihide : Filesim() {
    override val name = "Guccihide"
    override var mainUrl = "https://guccihide.com"
}

class Ahvsh : Filesim() {
    override val name = "Ahvsh"
    override var mainUrl = "https://ahvsh.com"
}

class Moviesm4u : Filesim() {
    override val mainUrl = "https://moviesm4u.com"
    override val name = "Moviesm4u"
}

class StreamhideTo : Filesim() {
    override val mainUrl = "https://streamhide.to"
    override val name = "Streamhide"
}

class StreamhideCom : Filesim() {
    override var name: String = "Streamhide"
    override var mainUrl: String = "https://streamhide.com"
}

class Movhide : Filesim() {
    override var name: String = "Movhide"
    override var mainUrl: String = "https://movhide.pro"
}

class Ztreamhub : Filesim() {
    override val mainUrl: String = "https://ztreamhub.com" //Here 'cause works
    override val name = "Zstreamhub"
}

open class Filesim : ExtractorApi() {
    override val name = "Filesim"
    override val mainUrl = "https://files.im"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val embedUrl = url.replace("/download/", "/e/")
        var pageResponse = app.get(embedUrl, referer = referer)

        // Audit-23 #45: first iframe may be an ad, blank, or
        // relative — app.get("")/app.get("/embed/...") threw
        // and the script/WebView fallbacks never ran. Take the
        // first iframe with a usable src and resolve it.
        val iframeSrc = pageResponse.document.select("iframe")
            .firstNotNullOfOrNull {
                it.attr("src").takeIf { src ->
                    src.isNotBlank() && !src.startsWith("about:", ignoreCase = true)
                }
            }
        if (iframeSrc != null) {
            val base = pageResponse.url
            val iframeUrl = when {
                iframeSrc.startsWith("http://", ignoreCase = true) ||
                    iframeSrc.startsWith("https://", ignoreCase = true) -> iframeSrc
                iframeSrc.startsWith("//") -> "https:$iframeSrc"
                iframeSrc.startsWith("/") ->
                    base.substringBefore("/", base) + "//" +
                        base.substringAfter("//").substringBefore("/") + iframeSrc
                else -> base.substringBeforeLast("/") + "/" + iframeSrc
            }
            pageResponse = if (!isPublicHttpUrl(iframeUrl)) pageResponse else try {
                getPublic(
                    iframeUrl,
                    headers = mapOf(
                        "Accept-Language" to "en-US,en;q=0.5",
                        "Sec-Fetch-Dest" to "iframe"
                    ),
                    referer = pageResponse.url
                ) ?: pageResponse
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Error) { throw e } catch (_: Throwable) {
                pageResponse
            }
        }

        val scriptData = if (!getPacked(pageResponse.text).isNullOrEmpty()) {
            getAndUnpack(pageResponse.text)
        } else {
            pageResponse.document.selectFirst("script:containsData(sources:)")?.data()
        }

        val linkFound = JwPlayerHelper.extractStreamLinks(scriptData.orEmpty(), name, mainUrl, callback, subtitleCallback)

        if (!linkFound) {
            // Fallback using WebViewResolver
            val resolver = WebViewResolver(
                interceptUrl = hoistedRegex1,
                additionalUrls = listOf(hoistedRegex2),
                useOkhttp = false,
                timeout = 15_000L
            )

            val interceptedUrl = app.get(
                url = pageResponse.url,
                referer = referer,
                interceptor = resolver
            ).url

            if (interceptedUrl.isNotEmpty()) {
                M3u8Helper.generateM3u8(
                    name,
                    interceptedUrl,
                    mainUrl
                ).forEach(callback)
            } else {
                Log.d("Filesim", "No m3u8 found via script or WebView fallback.")
            }
        }
    }
}
