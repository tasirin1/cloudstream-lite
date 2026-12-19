// ! Bu araç @keyiflerolsun tarafından | @KekikAkademi için yazılmıştır.

package com.lagradost.cloudstream3.extractors

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

// Audit-3 #46: constant regexes hoisted out of function bodies;
// they were recompiled on every call.
private val hoistedRegex1 = Regex("""file\":\"([^\"]+)""")


open class TRsTX : ExtractorApi() {
    override val name = "TRsTX"
    override val mainUrl = "https://trstx.org"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val extRef = referer ?: ""
        val videoReq = app.get(url, referer = extRef).text
        val file = hoistedRegex1.find(videoReq)?.groupValues?.get(1) ?: throw ErrorLoadingException("File not found")
        val postLink = "$mainUrl/" + file.replace("\\", "")
        val rawList = app.post(postLink, referer = extRef).parsedSafe<List<JsonElement>>() ?: throw ErrorLoadingException("Post link not found")
        // Audit-5 #42: safe cast — a non-object element in the
        // server array used to throw ClassCastException on the
        // hard cast and kill the whole extraction (same class as
        // Audit-4 #56 one step earlier in this pipeline).
        val postJson: List<TrstxVideoData> = rawList.drop(1).mapNotNull { item ->
            val mapItem = item as? Map<*, *> ?: return@mapNotNull null
            TrstxVideoData(
                title = mapItem["title"] as? String,
                file = mapItem["file"] as? String,
            )
        }

        val vidLinks = mutableSetOf<String>()
        val vidMap = mutableListOf<Map<String, String>>()
        for (item in postJson.take(64)) {
            // Audit-4 #56: isNullOrBlank — an empty file string
            // made substring(1) below throw and killed the whole
            // extraction instead of skipping one bad item.
            if (item.file.isNullOrBlank() || item.title == null) continue
            val fileUrl = "$mainUrl/playlist/" + item.file.substring(1) + ".txt"
            // Audit-23 #43: one failing item cancelled the rest
            // and every link already collected (callback ran
            // only after the loop).
            val videoData = try {
                app.post(fileUrl, referer = extRef).text
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                continue
            }
            if (!videoData.startsWith("http")) continue
            if (videoData in vidLinks) continue
            vidLinks.add(videoData)
            vidMap.add(mapOf(
                "title" to item.title,
                "videoData" to videoData,
            ))
        }

        for (mapEntry in vidMap) {
            val title = mapEntry["title"] ?: continue
            val m3uLink = mapEntry["videoData"] ?: continue
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "${this.name} - $title",
                    url = m3uLink,
                ) { this.referer = extRef }
            )
        }
    }

    @Serializable
    data class TrstxVideoData(
        @JsonProperty("title") @SerialName("title") val title: String? = null,
        @JsonProperty("file") @SerialName("file") val file: String? = null,
    )
}
