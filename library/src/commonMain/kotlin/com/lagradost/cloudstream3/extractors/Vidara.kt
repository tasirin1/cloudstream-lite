package com.lagradost.cloudstream3.extractors

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

class Vidavaca : Vidara() {
    override val mainUrl = "https://vidavaca.net"
}

class VidaaraxNet : Vidara() {
    override val mainUrl = "https://vidaarax.net"
}

class VidaaraxCom : Vidara() {
    override val mainUrl = "https://vidaarax.com"
}

class Vidaratem : Vidara() {
    override val mainUrl = "https://vidaratem.com"
}

class Vidaraw : Vidara() {
    override val mainUrl = "https://vidaraw.com"
}

class Vidarax : Vidara() {
    override val mainUrl = "https://vidarax.cc"
}

class Vidaraa : Vidara() {
    override val mainUrl = "https://vidaraa.cc"
}

class VidaraSo : Vidara() {
    override val mainUrl = "https://vidara.so"
}

class Odysseusa : Vidara() {
    override val mainUrl = "https://odysseusa.cc"
}

class Handfacesnap : Vidara() {
    override val mainUrl = "https://handfacesnap.cc"
}

class Namefacesnap : Vidara() {
    override val mainUrl = "https://namefacesnap.cc"
}

class Thebesthostertv : Vidara() {
    override val mainUrl = "https://thebesthosterv.com"
}

class Vidmatrixa : Vidara() {
    override val mainUrl = "https://vidmatrixa.com"
}

class VidChampions : Vidara() {
    override val mainUrl = "https://vidchampions.com/"
}

class Antarcticadocs : Vidara() {
    override val mainUrl = "https://antarcticadocs.com"
}

class Nameitweb : Vidara() {
    override val mainUrl = "https://nameitweb.com"
}

open class Vidara : ExtractorApi() {
    override val name = "Vidara"
    override val mainUrl = "https://vidara.to"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        // URLs sometimes contain a mirror selector query parameter, e.g. "https://vidara.to/xkNOuHSrCNMj?24"
        // that is not part of the file code and hence we must remove it
        val fileCode = url.substringAfterLast("/").substringBefore("?")
        val fileInfo = app.post(
            "$mainUrl/api/stream", json = mapOf(
                "filecode" to fileCode,
                "device" to "web"
            )
        ).parsedSafe<StreamUpFileInfo>() ?: return // Audit-7 #44
        callback.invoke(
            newExtractorLink(
                source = name,
                name = name,
                url = fileInfo.streamingUrl,
                type = ExtractorLinkType.M3U8,
            )
        )

        fileInfo.subtitles?.forEach { subtitle ->
            val language = subtitle.language ?: return@forEach
            val filePath = subtitle.filePath ?: return@forEach
            subtitleCallback.invoke(
                newSubtitleFile(language, filePath)
            )
        }
    }

    @Serializable
    private data class StreamUpFileInfo(
        @JsonProperty("title") @SerialName("title") val title: String? = null,
        @JsonProperty("thumbnail") @SerialName("thumbnail") val thumbnail: String? = null,
        @JsonProperty("streaming_url") @SerialName("streaming_url") val streamingUrl: String,
        @JsonProperty("subtitles") @SerialName("subtitles") val subtitles: List<StreamUpSubtitle>? = null,
    )

    @Serializable
    private data class StreamUpSubtitle(
        @JsonProperty("file_path") @SerialName("file_path") val filePath: String? = null,
        @JsonProperty("language") @SerialName("language") val language: String? = null,
    )
}
