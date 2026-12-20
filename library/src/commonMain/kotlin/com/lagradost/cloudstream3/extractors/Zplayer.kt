package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.helper.getPublic
import com.lagradost.cloudstream3.extractors.helper.isPublicHttpUrl
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.getAndUnpack

// Audit-3 #46: constant regexes hoisted out of function bodies;
// they were recompiled on every call.
private val hoistedRegex1 = Regex("""((https:|http:)//[^"'\s]{0,2048}?\.m3u8(?:\?[^"'\s]*)?)""")


class Zplayer: ZplayerV2() {
    override var name: String = "Zplayer"
    override var mainUrl: String = "https://zplayer.live"
}

class Upstream: ZplayerV2() {
    override var name: String = "Upstream" //Here 'cause works
    override var mainUrl: String = "https://upstream.to"
}

class Streamhub2: ZplayerV2() {
    override var name = "Streamhub" //Here 'cause works
    override var mainUrl = "https://streamhub.to"
}

open class ZplayerV2 : ExtractorApi() {
    override var name = "Zplayer V2"
    override var mainUrl = "https://v2.zplayer.live"
    override val requiresReferer = false

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink> {
        val doc = app.get(url).document
        // Audit-23 #43: sources was a plain mutableList added
        // from parallel amap coroutines (ArrayList race), and
        // one bad URL cancelled every sibling. Collect via
        // amap results instead, guarding each URL.
        val sources = mutableListOf<ExtractorLink>()
        doc.select("script")
            .filter { it.data().contains("eval(function(p,a,c,k,e,d)") }
            .take(16).forEach { script ->
            if (script.data().contains("eval(function(p,a,c,k,e,d)")) {
                val testdata = try {
                    getAndUnpack(script.data())
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    return@forEach
                }
                val found = hoistedRegex1.findAll(testdata).map {
                    it.value
                // Audit-25 #14: playlist URLs come from the
                // unpacked remote script — vet them and follow
                // redirects through the public guard.
                }.toList().distinct().filter { isPublicHttpUrl(it) }
                    .take(32).amap { urlm3u8 ->
                    try {
                        val testurl = getPublic(
                            urlm3u8, headers = mapOf("Referer" to url)
                        )?.text
                        if (testurl?.contains("EXTM3U") == true) {
                            M3u8Helper.generateM3u8(
                                name,
                                urlm3u8,
                                url,
                                headers = mapOf("Referer" to url)
                            )
                        } else {
                            emptyList()
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        emptyList()
                    }
                }
                found.forEach { sources.addAll(it) }
            }
        }
        return sources
    }
}