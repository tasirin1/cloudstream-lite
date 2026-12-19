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
        val evalAt = response.indexOf("eval")
        val endAt = if (evalAt >= 0) response.indexOf("</script>", evalAt) else -1
        if (evalAt >= 0 && endAt > evalAt) {
            val jsEval = response.substring(evalAt + 4, endAt)
            JsUnpacker("eval$jsEval").unpack()?.let { unPacked ->
                hoistedRegex2.find(unPacked)?.groupValues?.get(1)?.let { link ->
                    return listOf(
                        newExtractorLink(
                            source = this.name,
                            this.name,
                            link,
                        )
                    )
                }
            }
        }
        return null
    }
}