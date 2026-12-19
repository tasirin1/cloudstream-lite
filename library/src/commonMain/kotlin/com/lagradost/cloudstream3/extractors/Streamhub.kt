package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink

// Audit-3 #46: constant regexes hoisted out of function bodies;
// they were recompiled on every call.
private val hoistedRegex2 = Regex("sources:\\[\\{src:\"(.*?)\"")


open class Streamhub : ExtractorApi() {
    override var mainUrl = "https://streamhub.to"
    override var name = "Streamhub"
    override val requiresReferer = false

    override fun getExtractorUrl(id: String): String {
        return "$mainUrl/e/$id"
    }

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink>? {
        val response = app.get(url).text
        // Audit-23 #10: indexOf scan instead of
        // eval((.|\n)*?)</script> — quadratic on a body full of
        // "eval" with no closing script tag.
        // Audit-23 #45: try every eval block, not only the
        // first — a decoy/analytics eval used to end the
        // extraction before the real packed script.
        var searchFrom = 0
        while (true) {
            val evalAt = response.indexOf("eval", searchFrom)
            if (evalAt < 0) break
            val endAt = response.indexOf("</script>", evalAt)
            if (endAt <= evalAt) break
            searchFrom = endAt + 9
            val jsEval = response.substring(evalAt + 4, endAt)
            val unPacked = try {
                JsUnpacker("eval$jsEval").unpack()
            } catch (_: Throwable) {
                null
            } ?: continue
            val link = hoistedRegex2.find(unPacked)?.groupValues?.get(1)
                ?.takeIf { it.isNotBlank() } ?: continue
            return listOf(
                newExtractorLink(
                    source = this.name,
                    this.name,
                    link,
                )
            )
        }
        return null
    }
}