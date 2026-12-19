package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink

// Audit-3 #46: constant regexes hoisted out of function bodies;
// they were recompiled on every call.
private val hoistedRegex1 = Regex("""\[(.*?)\](.*)""")


open class SecvideoOnline : ExtractorApi() {
    override val name: String = "Secvideo1"
    override val mainUrl: String = "https://secvideo1.online"
    override val requiresReferer: Boolean = false

    private val fileListRegex = Regex("""file:\s*"([^"]*)\"""")
    private val subtitleListRegex = Regex("""subtitle:\s*"([^"]*)\"""")
    private val labelSourceRegex = hoistedRegex1

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val doc = app.get(url, referer = referer).document
        for (script in doc.select("script").take(32)) {
            val files = fileListRegex.findAll(script.data())
                .mapNotNull { it.groupValues.getOrNull(1)?.split(",") }
                .flatten()
                .distinct()

            for (file in files.take(64)) {
                val labelAndSourceMatch = labelSourceRegex.find(file) ?: continue
                if (labelAndSourceMatch.groupValues[2].isBlank()) continue
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = name,
                        url = labelAndSourceMatch.groupValues[2]
                    ) {
                        quality = labelAndSourceMatch.groupValues[1].replace("p", "").toIntOrNull()
                            ?: Qualities.Unknown.value
                        this.type = ExtractorLinkType.VIDEO
                    }
                )
            }

            val subtitles = subtitleListRegex.findAll(script.data())
                .mapNotNull { it.groupValues.getOrNull(1)?.split(",") }
                .flatten()
                .distinct()

            for (subtitle in subtitles.take(64)) {
                val languageAndSourceMatch = labelSourceRegex.find(subtitle) ?: continue
                if (languageAndSourceMatch.groupValues[2].isBlank()) continue
                subtitleCallback.invoke(
                    newSubtitleFile(
                        lang = languageAndSourceMatch.groupValues[1],
                        url = languageAndSourceMatch.groupValues[2]
                    )
                )
            }
        }
    }
}

class FsstOnline : SecvideoOnline() {
    override val name: String = "FsstOnline"
    override val mainUrl: String = "https://fsst.online"
}

class CsstOnline : SecvideoOnline() {
    override val name: String = "CsstOnline"
    override val mainUrl: String = "https://csst.online"
}

class DsstOnline : SecvideoOnline() {
    override val name: String = "DsstOnline"
    override val mainUrl: String = "https://dsst.online"
}