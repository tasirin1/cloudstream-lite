// ! Bu araç @keyiflerolsun tarafından | @KekikAkademi için yazılmıştır.

package com.lagradost.cloudstream3.extractors

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

open class VideoSeyred : ExtractorApi() {
    override val name = "VideoSeyred"
    override val mainUrl = "https://videoseyred.in"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val extRef = referer ?: ""
        val videoId = url.substringAfter("embed/").substringBefore("?")
        val videoUrl = "$mainUrl/playlist/$videoId.json"
        val responseRaw = app.get(videoUrl)
        val responseList = tryParseJson<List<VideoSeyredSource>>(responseRaw.text) ?: throw ErrorLoadingException("VideoSeyred")
        // Audit-6 #35: a deleted video returns a VALID empty
        // array — [0] threw a raw IndexOutOfBoundsException
        // instead of this extractor's clean error.
        val response = responseList.firstOrNull() ?: throw ErrorLoadingException("VideoSeyred")
        for (track in response.tracks.orEmpty().take(32)) {
            if (track.label != null && track.kind == "captions" && !track.file.isNullOrBlank()) {
                subtitleCallback.invoke(
                    newSubtitleFile(
                        lang = track.label,
                        url = fixUrl(track.file!!),
                    )
                )
            }
        }

        for (source in response.sources.orEmpty().take(32)) {
            val file = source.file?.takeIf {
                it.isNotBlank() &&
                    com.lagradost.cloudstream3.extractors.helper.isPublicHttpUrl(it)
            } ?: continue
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = this.name,
                    url = file,
                ) {
                    this.referer = "$mainUrl/"
                    this.quality = Qualities.Unknown.value
                }
            )
        }
    }

    @Serializable
    data class VideoSeyredSource(
        @JsonProperty("image") @SerialName("image") val image: String? = null,
        @JsonProperty("title") @SerialName("title") val title: String? = null,
        @JsonProperty("sources") @SerialName("sources") val sources: List<VSSource>? = null,
        @JsonProperty("tracks") @SerialName("tracks") val tracks: List<VSTrack>? = null,
    )

    @Serializable
    data class VSSource(
        @JsonProperty("file") @SerialName("file") val file: String? = null,
        @JsonProperty("type") @SerialName("type") val type: String? = null,
        @JsonProperty("default") @SerialName("default") val default: String? = null,
    )

    @Serializable
    data class VSTrack(
        @JsonProperty("file") @SerialName("file") val file: String? = null,
        @JsonProperty("kind") @SerialName("kind") val kind: String? = null,
        @JsonProperty("language") @SerialName("language") val language: String? = null,
        @JsonProperty("label") @SerialName("label") val label: String? = null,
        @JsonProperty("default") @SerialName("default") val default: String? = null,
    )
}
