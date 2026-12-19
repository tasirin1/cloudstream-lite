// ! Bu araç @keyiflerolsun tarafından | @KekikAkademi için yazılmıştır.

package com.lagradost.cloudstream3.extractors

import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*

// Audit-3 #46: constant regexes hoisted out of function bodies;
// they were recompiled on every call.
private val hoistedRegex1 = Regex("""file": "([^"]*)",""")
private val hoistedRegex3 = Regex("""file":"([^"]*)","label""")


open class RapidVid : ExtractorApi() {
    override val name            = "RapidVid"
    override val mainUrl         = "https://rapidvid.net"
    override val requiresReferer = true

    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val extRef   = referer ?: ""
        val videoReq = app.get(url, referer=extRef).text

        val subUrls = mutableSetOf<String>()
        Regex("""captions\",\"file\":\"([^\"]+)\",\"label\":\"([^\"]+)\"""").findAll(videoReq).forEach {
            val (subUrl, subLang) = it.destructured

            if (subUrl in subUrls) { return@forEach }
            subUrls.add(subUrl)

            subtitleCallback.invoke(
                newSubtitleFile(
                    lang = subLang.replace("\\u0131", "ı").replace("\\u0130", "İ").replace("\\u00fc", "ü").replace("\\u00e7", "ç"),
                    url  = fixUrl(subUrl.replace("\\", ""))
                )
            )
        }

        var extractedValue   = hoistedRegex1.find(videoReq)?.groupValues?.get(1)
        var decoded: String? = null

        if (extractedValue != null) {
            // Audit-6 #17: the captured value was hex-decoded
            // unguarded — a plain (unescaped) URL or any non-hex
            // chunk threw NumberFormatException and killed the
            // extraction even when the page held a usable link.
            // A value that is already a URL is used as-is; a
            // value that fails to decode fails cleanly.
            decoded = if (extractedValue.contains("://")) {
                extractedValue
            } else {
                try {
                    extractedValue.split("\\x").filter { it.isNotEmpty() }
                        .map { it.toInt(16).toByte() }.toByteArray().decodeToString()
                } catch (_: Exception) {
                    null // Audit-24 #21: eval fallback below
                }
            }
        }
        if (decoded.isNullOrBlank()) {
            // Audit-24 #15: slice by markers instead of a
            // 200 KB lazy regex rescanned per "};" on the page.
            val evalStart = videoReq.indexOf("eval(function")
            val playedAt = if (evalStart >= 0) videoReq.indexOf("var played =", evalStart) else -1
            if (evalStart < 0 || playedAt < 0) throw ErrorLoadingException("File not found")
            val evalJWSsetup = videoReq.substring(evalStart, playedAt)
            val JWSsetup      = getAndUnpack(getAndUnpack(evalJWSsetup)).replace("\\\\", "\\")
            extractedValue  = hoistedRegex3.find(JWSsetup)?.groupValues?.get(1)?.replace("\\\\x", "")

            // Audit-6 #17: same unguarded hex decode as above —
            // non-hex chunks and odd lengths now fail cleanly
            // instead of throwing NumberFormatException.
            decoded = extractedValue?.let { value ->
                try {
                    if (value.length % 2 != 0) null
                    else value.chunked(2).map { it.toInt(16).toByte() }
                        .toByteArray().decodeToString()
                } catch (_: Exception) {
                    null
                }
            } ?: throw ErrorLoadingException("File not found")
        }

        callback.invoke(
            newExtractorLink(
                source  = this.name,
                name    = this.name,
                url     = decoded,
                type    = ExtractorLinkType.M3U8
            ) {
                this.referer = extRef
                this.quality = Qualities.Unknown.value
            }
        )
    }
}