package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.helper.JwPlayerHelper
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.getPacked

open class StreamoUpload : ExtractorApi() {
    override val name = "StreamoUpload"
    override val mainUrl = "https://streamoupload.xyz"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val response = app.get(url, referer = referer)
        // Audit-23 #47: stop at the first script that yields
        // links instead of unpacking every packed script.
        for (script in response.document.select("script")
            .filter { getPacked(it.data()) != null }.take(32)) {
            if (getPacked(script.data()) != null) {
                val data = getAndUnpack(script.data())
                if (JwPlayerHelper.extractStreamLinks(
                        data, name, mainUrl, callback, subtitleCallback
                    )
                ) return
            }
        }
    }
}
