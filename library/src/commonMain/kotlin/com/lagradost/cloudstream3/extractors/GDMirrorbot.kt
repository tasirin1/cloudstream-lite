package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.extractors.helper.isPublicHttpUrl
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.amapLimited
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64Decode
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorApi
import kotlinx.coroutines.CancellationException
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import io.ktor.http.Url
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Audit-3 #46: constant regexes hoisted out of function bodies;
// they were recompiled on every call.
private val hoistedRegex1 = Regex("""/tv/\d+/(\d+)/""")
private val hoistedRegex2 = Regex("""/tv/\d+/\d+/(\d+)""")
private val finalIdRegex = Regex("""FinalID\s*=\s*"([^"]+)""")
private val myKeyRegex = Regex("""myKey\s*=\s*"([^"]+)""")
private val idTypeRegex = Regex("""idType\s*=\s*"([^"]+)""")
private val baseUrlRegex = Regex("""let\s+baseUrl\s*=\s*"([^"]+)""")


class Techinmind : GDMirrorbot() {
    override val name = "Techinmind Cloud AIO"
    override val mainUrl = "https://stream.techinmind.space"
    override val requiresReferer = true
}

open class GDMirrorbot : ExtractorApi() {
    override val name = "GDMirrorbot"
    override val mainUrl = "https://gdmirrorbot.nl"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val (sid, host) = if (!url.contains("key=")) {
            Pair(url.substringAfterLast("embed/"), getBaseUrl(app.get(url).url))
        } else {
            var pageText = app.get(url).text
            val finalId = finalIdRegex.find(pageText)?.groupValues?.get(1)
            val myKey = myKeyRegex.find(pageText)?.groupValues?.get(1)
            val idType = idTypeRegex.find(pageText)?.groupValues?.get(1) ?: "imdbid"
            val baseUrl = baseUrlRegex.find(pageText)?.groupValues?.get(1)
            val hostUrl = baseUrl?.let { runCatching { getBaseUrl(it) }.getOrNull() }
            if (finalId != null && myKey != null) {
                val apiUrl = if (url.contains("/tv/")) {
                    val season = hoistedRegex1.find(url)?.groupValues?.get(1) ?: "1"
                    val episode = hoistedRegex2.find(url)?.groupValues?.get(1) ?: "1"
                    "$mainUrl/myseriesapi?tmdbid=$finalId&season=$season&epname=$episode&key=$myKey"
                } else "$mainUrl/mymovieapi?$idType=$finalId&key=$myKey"
                pageText = app.get(apiUrl).text
            }

            val embedData = tryParseJson<EmbedData>(pageText)
            val embedId = url.substringAfterLast("/")
            val sidValue = embedData?.data?.firstOrNull()?.fileSlug
                ?.takeIf { it.isNotBlank() } ?: embedId
            Pair(sidValue, hostUrl)
        }

        // Audit-26 #9: host comes from the remote page
        // (baseUrl / final redirect) — never POST the sid to
        // a LAN/internal address it names, and a missing
        // baseUrl used to POST to the literal "null/...".
        val postUrl = host?.let { "$it/embedhelper.php" }
            ?.takeIf { isPublicHttpUrl(it) } ?: return
        val postData = mapOf("sid" to sid)
        val responseText = app.post(postUrl, data = postData).text

        val root = tryParseJson<EmbedHelper>(responseText) ?: return
        val siteUrls = root.siteUrls ?: return
        val siteFriendlyNames = root.siteFriendlyNames

        // mresult can arrive as a JSON object or a base64-encoded string
        val mresult: Map<String, String>? = run {
            val raw = responseText
                .substringAfter("\"mresult\":")
                .trimStart()
            when {
                raw.startsWith("\"") -> {
                    // Audit-23 #45: base64-encoded string. The
                    // old trim('"') only stripped quotes at the
                    // very ends, but raw continues with "},..."
                    // after the closing quote, so the decode
                    // always failed and the whole extraction
                    // returned despite valid siteUrls.
                    val encoded = raw.substring(1).substringBefore("\"")
                    tryParseJson<Map<String, String>>(
                        try { base64Decode(encoded) } catch (_: Exception) { null }
                    )
                }
                raw.startsWith("{") -> tryParseJson<Map<String, String>>(
                    raw.substringBefore("\n}").substringBefore(",\n\"").let { "$it" }
                        .let { responseText.substringAfter("\"mresult\":").trimStart() }
                )
                else -> null
            }
        }

        if (mresult == null) return
        // Audit-24 #17: build+validate URLs before the cap so
        // junk mirrors cannot push valid ones out of quota.
        val mirrors = siteUrls.keys.intersect(mresult.keys).mapNotNull { key ->
            val base = siteUrls[key]?.trimEnd('/') ?: return@mapNotNull null
            val path = mresult[key]?.trimStart('/') ?: return@mapNotNull null
            val fullUrl = "$base/$path"
            if (!isPublicHttpUrl(fullUrl)) null else key to fullUrl
        }.take(32)
        // Audit-27 (Sedang): up to 32 mirrors were
        // extracted strictly sequentially — one slow
        // mirror delayed every later source by its full
        // timeout. Bounded-parallel instead.
        mirrors.amapLimited(8) { (key, fullUrl) ->
            val friendlyName = siteFriendlyNames?.get(key) ?: key
            try {
                when (friendlyName) {
                    "StreamHG", "EarnVids" -> VidHidePro().getUrl(fullUrl, referer, subtitleCallback, callback)
                    "RpmShare", "UpnShare", "StreamP2p" -> VidStack().getUrl(fullUrl, referer, subtitleCallback, callback)
                    else -> loadExtractor(fullUrl, referer ?: mainUrl, subtitleCallback, callback)
                }
            } catch (e: CancellationException) {
                // Audit-13 #31: cancellation is not a mirror
                // failure — rethrow instead of logging a fake
                // error and walking every remaining mirror for
                // a dead load (same class as Audit-12 #10).
                throw e
            } catch (e: Exception) {
                // Audit-27 (Rendah): mirror URL may carry
                // tokens; log the name only.
                Log.e("GDMirrorbot", "Failed to extract from $friendlyName: ${e::class.simpleName}")
            }
        }
    }

    private fun getBaseUrl(url: String): String {
        return Url(url).let { "${it.protocol.name}://${it.host}" }
    }

    @Serializable
    private data class EmbedData(
        @JsonProperty("data") @SerialName("data") val data: List<FileSlug>? = null,
    )

    @Serializable
    private data class FileSlug(
        @JsonProperty("fileslug") @SerialName("fileslug") val fileSlug: String? = null,
    )

    @Serializable
    private data class EmbedHelper(
        @JsonProperty("siteUrls") @SerialName("siteUrls") val siteUrls: Map<String, String>? = null,
        @JsonProperty("siteFriendlyNames") @SerialName("siteFriendlyNames") val siteFriendlyNames: Map<String, String>? = null,
    )
}
