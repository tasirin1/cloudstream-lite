package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*

// Audit-3 #46: constant regexes hoisted out of function bodies;
// they were recompiled on every call.
private val hoistedRegex2 = Regex("""src:"([^"]{0,8192})",type""")


open class Maxstream : ExtractorApi() {
    override var name = "Maxstream"
    override var mainUrl = "https://maxstream.video/"
    override val requiresReferer = false
    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink>? {
        val extractedLinksList: MutableList<ExtractorLink> = mutableListOf()
        val response = app.get(url).text
        // Audit-23 #49: indexOf scan instead of the quadratic
        // eval((.|\n)*?)</script> regex.
        // Audit-24 #20: try each eval block, not only the first.
        var extractedUrl: String? = null
        var searchFrom = 0
        var attempts = 0
        while (extractedUrl.isNullOrBlank() && attempts < 16) {
            attempts++
            val evalAt = response.indexOf("cript\">eval", searchFrom)
            if (evalAt < 0) break
            val endAt = response.indexOf("</script>", evalAt)
            if (endAt <= evalAt) break
            val unpacked = JsUnpacker(response.substring(evalAt + 11, endAt)).unpack()
            extractedUrl = unpacked?.let { hoistedRegex2.find(it) }?.groups?.get(1)?.value
            searchFrom = endAt + 1
        }
        // Audit-24 #38: raw-page fallback + public guard.
        if (extractedUrl.isNullOrBlank()) {
            extractedUrl = hoistedRegex2.find(response)?.groups?.get(1)?.value
        }
        val streamUrl = extractedUrl?.takeIf {
            com.lagradost.cloudstream3.extractors.helper.isPublicHttpUrl(it)
        } ?: return null

        M3u8Helper.generateM3u8(
            name,
            streamUrl,
            url,
            headers = mapOf("referer" to url)
        ).forEach { link ->
            extractedLinksList.add(link)
        }

        return extractedLinksList
    }
}