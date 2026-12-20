package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.helper.JwPlayerHelper
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.JsUnpacker

open class Supervideo : ExtractorApi() {
    override var name = "Supervideo"
    override var mainUrl = "https://supervideo.cc"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val response = app.get(url).text
        // Audit-23 #10: indexOf scan instead of
        // eval((.|\n)*?)</script> — quadratic on a body full of
        // "eval" with no closing script tag.
        // Audit-23 #45: try every eval block until one yields
        // links; the first may be a decoy.
        var searchFrom = 0
        while (true) {
            val evalAt = response.indexOf("eval", searchFrom)
            if (evalAt < 0) break
            val endAt = response.indexOf("</script>", evalAt)
            if (endAt <= evalAt) break
            searchFrom = endAt + 9
            val jstounpack = response.substring(evalAt + 4, endAt)
            val unpacked = try {
                JsUnpacker(jstounpack).unpack()
            } catch (e: Error) { throw e } catch (_: Throwable) {
                null
            } ?: continue
            if (JwPlayerHelper.extractStreamLinks(
                    unpacked, name, mainUrl, callback, subtitleCallback
                )
            ) return
        }
    }
}