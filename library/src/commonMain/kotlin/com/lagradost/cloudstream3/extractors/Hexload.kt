package com.lagradost.cloudstream3.extractors

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Audit-3 #46: constant regexes hoisted out of function bodies;
// they were recompiled on every call.
private val hoistedRegex1 = Regex("""(\w{1,64}):\s*['"](\w{1,256})['"]""")


class Hexload: ExtractorApi() {
    override val name: String = "Hexload"
    override val mainUrl: String = "https://hexload.com"
    override val requiresReferer: Boolean = false

    private val jsDictEntryRegex = hoistedRegex1

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val respData = app.get(url).text.substringAfter("data: {").substringBefore("success:")
        val requestArgs = jsDictEntryRegex.findAll(respData).associate {
            it.groupValues[1] to it.groupValues[2]
        }
        // Audit-28 (Rendah): requestArgs carries the
        // download token/hash — never log it.
        val streamResponse = app.post("$mainUrl/download", data = requestArgs)
            .parsedSafe<StreamResponse>() ?: return // Audit-7 #44

        callback.invoke(newExtractorLink(
            name = name,
            source = name,
            url = streamResponse.result.url
        ))
    }

    @Serializable
    private data class StreamResponse(
        val result: StreamResult,
        @JsonProperty("server_time")
        @SerialName("server_time")
        val serverTime: String? = null,
        val msg: String? = null,
        val status: Long? = null,
    )

    @Serializable
    private data class StreamResult(
        val size: String? = null,
        val url: String,
        @JsonProperty("content_type")
        @SerialName("content_type")
        val contentType: String? = null,
        @JsonProperty("thumb_url")
        @SerialName("thumb_url")
        val thumbUrl: String? = null,
        @JsonProperty("image_url")
        @SerialName("image_url")
        val imageUrl: String? = null,
        @JsonProperty("file_name")
        @SerialName("file_name")
        val fileName: String? = null,
        val md5: String? = null,
    )
}
