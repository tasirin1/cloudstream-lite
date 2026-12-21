package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink

/**
 * Slim #12: NewPipeExtractor (the old YouTube extraction backend,
 * used only for trailers) is removed. This stub keeps the class,
 * mainUrl and name so the extension ABI is unchanged; getUrl is a
 * no-op and the extractor is no longer registered in extractorApis.
 */
actual open class YoutubeExtractor actual constructor() : ExtractorApi() {

    actual override val mainUrl = "https://www.youtube.com"
    actual override val name = "YouTube"
    actual override val requiresReferer = false

    actual override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        // No-op: YouTube extraction removed with trailers (Slim #12).
    }
}
