package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.extractors.helper.getPublic
import com.lagradost.cloudstream3.extractors.helper.isPublicHttpUrl
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64DecodeArray
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.DelicateCryptographyApi
import dev.whyoleg.cryptography.algorithms.AES
import io.ktor.http.Url
import io.ktor.http.decodeURLPart
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

class Bysezejataos : ByseSX() {
    override val name = "Bysezejataos"
    override val mainUrl = "https://bysezejataos.com"
}

class ByseBuho : ByseSX() {
    override val name = "ByseBuho"
    override val mainUrl = "https://bysebuho.com"
}

class ByseVepoin : ByseSX() {
    override val name = "ByseVepoin"
    override val mainUrl = "https://bysevepoin.com"
}

class ByseQekaho : ByseSX() {
    override val name = "ByseQekaho"
    override val mainUrl = "https://byseqekaho.com"
}

open class ByseSX : ExtractorApi() {
    override val name = "Byse"
    override val mainUrl = "https://byse.sx"
    override val requiresReferer = true

    private val aesGcm = CryptographyProvider.Default.get(AES.GCM)

    private fun b64UrlDecode(s: String): ByteArray {
        val fixed = s.replace('-', '+').replace('_', '/')
        val pad = (4 - fixed.length % 4) % 4
        return base64DecodeArray(fixed + "=".repeat(pad))
    }

    private fun getBaseUrl(url: String): String {
        return Url(url).let { "${it.protocol.name}://${it.host}" }
    }

    private fun getCodeFromUrl(url: String): String {
        val path = Url(url).encodedPath.decodeURLPart()
        return path.trimEnd('/').substringAfterLast('/')
    }

    private suspend fun getDetails(mainUrl: String): DetailsRoot? {
        val base = getBaseUrl(mainUrl)
        val code = getCodeFromUrl(mainUrl)
        val url = "$base/api/videos/$code/embed/details"
        return app.get(url).parsedSafe<DetailsRoot>()
    }

    private suspend fun getPlayback(mainUrl: String): PlaybackRoot? {
        val details = getDetails(mainUrl) ?: return null
        val embedFrameUrl = details.embedFrameUrl
        if (!isPublicHttpUrl(embedFrameUrl)) return null
        val embedBase = getBaseUrl(embedFrameUrl)
        val code = getCodeFromUrl(embedFrameUrl)
        val playbackUrl = "$embedBase/api/videos/$code/embed/playback"
        val headers = mapOf(
            "accept" to "*/*",
            "accept-language" to "en-US,en;q=0.5",
            "priority" to "u=1, i",
            "referer" to embedFrameUrl,
            "x-embed-parent" to mainUrl,
        )
        // Audit-25 #14: playback host came from remote JSON;
        // redirects must stay on the public internet too.
        return getPublic(playbackUrl, headers = headers)?.parsedSafe<PlaybackRoot>()
    }

    private fun buildAesKey(playback: Playback): ByteArray? {
        // Audit-6 #16: keyParts comes from the server's playback
        // JSON and was indexed [0]/[1] unguarded, outside any
        // try/catch — a partial payload (0-1 parts) threw
        // IndexOutOfBoundsException and killed extraction for
        // every Byse* host instead of failing cleanly.
        //
        // Audit-7 #48: the base64url DECODE itself was still
        // unguarded — a part that is present but not valid
        // base64url threw IllegalArgumentException here, before
        // decryptPlayback's try block is ever reached.
        return try {
            val p1 = playback.keyParts.getOrNull(0)?.let { b64UrlDecode(it) } ?: return null
            val p2 = playback.keyParts.getOrNull(1)?.let { b64UrlDecode(it) } ?: return null
            p1 + p2
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    @OptIn(DelicateCryptographyApi::class)
    private suspend fun decryptPlayback(playback: Playback): String? {
        val keyBytes = buildAesKey(playback) ?: return null
        // Audit-6 #16: malformed base64url in iv/payload threw
        // IllegalArgumentException on the same unguarded path.
        val plainBytes = try {
            val ivBytes = b64UrlDecode(playback.iv)
            val cipherBytes = b64UrlDecode(playback.payload)

            val aesKey = aesGcm.keyDecoder().decodeFromByteArray(AES.Key.Format.RAW, keyBytes)
            // 128-bit GCM tag (default)
            val cipher = aesKey.cipher()
            cipher.decryptWithIv(ivBytes, cipherBytes)
        } catch (_: Exception) {
            return null
        }

        var jsonStr = plainBytes.decodeToString()
        if (jsonStr.startsWith("\uFEFF")) jsonStr = jsonStr.substring(1)

        val root = try {
            tryParseJson<PlaybackDecrypt>(jsonStr)
        } catch (_: Exception) {
            return null
        }

        return root?.sources?.firstOrNull()?.url
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val refererUrl = getBaseUrl(url)
        val playbackRoot = getPlayback(url) ?: return
        val streamUrl = decryptPlayback(playbackRoot.playback) ?: return
        // Audit-25 #14: decrypted stream URL is second-order.
        if (!isPublicHttpUrl(streamUrl)) return

        val headers = mapOf("Referer" to refererUrl)
        M3u8Helper.generateM3u8(
            name,
            streamUrl,
            mainUrl,
            headers = headers,
        ).forEach(callback)
    }
}

@Serializable
data class DetailsRoot(
    @JsonProperty("id") @SerialName("id") val id: Long? = null,
    @JsonProperty("code") @SerialName("code") val code: String? = null,
    @JsonProperty("title") @SerialName("title") val title: String? = null,
    @JsonProperty("poster_url") @SerialName("poster_url") val posterUrl: String? = null,
    @JsonProperty("description") @SerialName("description") val description: String? = null,
    @JsonProperty("created_at") @SerialName("created_at") val createdAt: String? = null,
    @JsonProperty("owner_private") @SerialName("owner_private") val ownerPrivate: Boolean? = null,
    @JsonProperty("embed_frame_url") @SerialName("embed_frame_url") val embedFrameUrl: String,
)

@Serializable
data class PlaybackRoot(
    @JsonProperty("playback") @SerialName("playback") val playback: Playback,
)

@Serializable
data class Playback(
    @JsonProperty("algorithm") @SerialName("algorithm") val algorithm: String? = null,
    @JsonProperty("iv") @SerialName("iv") val iv: String,
    @JsonProperty("payload") @SerialName("payload") val payload: String,
    @JsonProperty("key_parts") @SerialName("key_parts") val keyParts: List<String>,
    @JsonProperty("expires_at") @SerialName("expires_at") val expiresAt: String? = null,
    @JsonProperty("decrypt_keys") @SerialName("decrypt_keys") val decryptKeys: DecryptKeys? = null,
    @JsonProperty("iv2") @SerialName("iv2") val iv2: String? = null,
    @JsonProperty("payload2") @SerialName("payload2") val payload2: String? = null,
)

@Serializable
data class DecryptKeys(
    @JsonProperty("edge_1") @SerialName("edge_1") val edge1: String,
    @JsonProperty("edge_2") @SerialName("edge_2") val edge2: String,
    @JsonProperty("legacy_fallback") @SerialName("legacy_fallback") val legacyFallback: String,
)

@Serializable
data class PlaybackDecrypt(
    @JsonProperty("sources") @SerialName("sources") val sources: List<PlaybackDecryptSource>,
)

@Serializable
data class PlaybackDecryptSource(
    @JsonProperty("quality") @SerialName("quality") val quality: String? = null,
    @JsonProperty("label") @SerialName("label") val label: String? = null,
    @JsonProperty("mime_type") @SerialName("mime_type") val mimeType: String? = null,
    @JsonProperty("url") @SerialName("url") val url: String,
    @JsonProperty("bitrate_kbps") @SerialName("bitrate_kbps") val bitrateKbps: Long? = null,
    @JsonProperty("height") @SerialName("height") val height: Int? = null,
)
