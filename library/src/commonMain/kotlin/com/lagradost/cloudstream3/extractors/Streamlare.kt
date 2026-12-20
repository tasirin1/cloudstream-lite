package com.lagradost.cloudstream3.extractors

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.nicehttp.RequestBodyTypes
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody

// Audit-3 #46: constant regexes hoisted out of function bodies;
// they were recompiled on every call.
private val hoistedRegex1 = Regex("""/e/([^/]*)""")


class Streamlare : Slmaxed() {
    override val name = "Streamlare"
    override val mainUrl = "https://streamlare.com/"
}

open class Slmaxed : ExtractorApi() {
    // Audit-25 #42: registered in v4.9.36 still labelled
    // Streamlare, so its links showed the wrong source.
    override val name = "Slmaxed"
    override val mainUrl = "https://slmaxed.com/"
    override val requiresReferer = true

    // https://slmaxed.com/e/oLvgezw3LjPzbp8E -> oLvgezw3LjPzbp8E
    val embedRegex = hoistedRegex1
    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink>? {
        // Audit-3 #48: a non-embed URL used to NPE on the !! here.
        val id = embedRegex.find(url)?.groupValues?.get(1) ?: return null
        // Audit-8 #16: this was the last throwing .parsed<> in
        // the extractors tree — an HTML error/rate-limit page
        // from the API escaped as a raw SerializationException
        // instead of a clean no-result.
        val json = app.post(
            "${mainUrl}api/video/stream/get",
            requestBody = """{"id":"$id"}""".toRequestBody(RequestBodyTypes.JSON.toMediaTypeOrNull()),
        ).parsedSafe<JsonResponse>() ?: return null
        return json.result?.mapNotNull {
            it.value.let { result ->
                newExtractorLink(
                    this.name,
                    this.name,
                    result.file ?: return@mapNotNull null,
                    type = if (result.type?.contains("hls", ignoreCase = true) == true) ExtractorLinkType.M3U8 else INFER_TYPE,
                ) {
                    this.referer = url
                    this.quality = result.label?.replace("p", "", ignoreCase = true)?.trim()?.toIntOrNull()
                        ?: Qualities.Unknown.value
                }
            }
        }
    }

    @Serializable
    data class JsonResponse(
        @JsonProperty("status") @SerialName("status") val status: String? = null,
        @JsonProperty("message") @SerialName("message") val message: String? = null,
        @JsonProperty("type") @SerialName("type") val type: String? = null,
        @JsonProperty("token") @SerialName("token") val token: String? = null,
        @JsonProperty("result") @SerialName("result") val result: Map<String, Result>? = null,
    )

    @Serializable
    data class Result(
        @JsonProperty("label") @SerialName("label") val label: String? = null,
        @JsonProperty("file") @SerialName("file") val file: String? = null,
        @JsonProperty("type") @SerialName("type") val type: String? = null,
    )
}
