package com.lagradost.cloudstream3.extractors.helper

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.amapLimited
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64Decode
import com.lagradost.cloudstream3.base64DecodeArray
import com.lagradost.cloudstream3.base64Encode
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.mvvm.safeApiCall
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.DelicateCryptographyApi
import dev.whyoleg.cryptography.algorithms.AES
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.jsoup.nodes.Document
import com.lagradost.cloudstream3.extractors.helper.isPublicHttpUrl

// Audit-3 #46: constant regexes hoisted out of function bodies;
// they were recompiled on every call.
private val hoistedRegex1 = Regex("id=([^&]+)")


object GogoHelper {

    private val aesCbc = CryptographyProvider.Default.get(AES.CBC)

    /**
     * @param id base64Decode(show_id) + IV
     * @return the encryption key
     */
    private fun getEncryptionKey(id: String): String? {
        return safe {
            id.map {
                it.code.toString(16)
            }.joinToString("").substring(0, 32)
        }
    }

    // https://github.com/saikou-app/saikou/blob/45d0a99b8a72665a29a1eadfb38c506b842a29d7/app/src/main/java/ani/saikou/parsers/anime/extractors/GogoCDN.kt#L97
    // No Licence on the function
    @OptIn(DelicateCryptographyApi::class)
    private suspend fun cryptoHandler(
        string: String,
        iv: String,
        secretKeyString: String,
        encrypt: Boolean = true,
    ): String {
        val ivBytes = iv.encodeToByteArray()
        val keyBytes = secretKeyString.encodeToByteArray()
        val aesKey = aesCbc.keyDecoder().decodeFromByteArray(AES.Key.Format.RAW, keyBytes)
        val cipher = aesKey.cipher(padding = true)

        return if (!encrypt) {
            val plainBytes = cipher.decryptWithIv(ivBytes, base64DecodeArray(string))
            plainBytes.decodeToString()
        } else {
            base64Encode(cipher.encryptWithIv(ivBytes, string.encodeToByteArray()))
        }
    }

    /**
     * @param iframeUrl something like https://gogoplay4.com/streaming.php?id=XXXXXX
     * @param mainApiName used for ExtractorLink names and source
     * @param iv secret iv from site, required non-null if isUsingAdaptiveKeys is off
     * @param secretKey secret key for decryption from site, required non-null if isUsingAdaptiveKeys is off
     * @param secretDecryptKey secret key to decrypt the response json, required non-null if isUsingAdaptiveKeys is off
     * @param isUsingAdaptiveKeys generates keys from IV and ID, see [getEncryptionKey]
     * @param isUsingAdaptiveData generate encrypt-ajax data based on $("script[data-name='episode']")[0].dataset.value
     */
    suspend fun extractVidstream(
        iframeUrl: String,
        mainApiName: String,
        callback: (ExtractorLink) -> Unit,
        iv: String?,
        secretKey: String?,
        secretDecryptKey: String?,
        // This could be removed, but i prefer it verbose
        isUsingAdaptiveKeys: Boolean,
        isUsingAdaptiveData: Boolean,
        // If you don't want to re-fetch the document
        iframeDocument: Document? = null,
    ) = safeApiCall {
        if ((iv == null || secretKey == null || secretDecryptKey == null) && !isUsingAdaptiveKeys)
            return@safeApiCall

        // Audit-4 #18: was !! — an iframe URL without an id
        // crashed with an NPE instead of yielding no links.
        val id = hoistedRegex1.find(iframeUrl)?.value?.removePrefix("id=") ?: return@safeApiCall

        // Audit-30 C#7: the iframe URL is second-order
        // (scraped from a provider page) but was fetched
        // unguarded, redirects included — a LAN iframe was
        // fetched and its encrypt-ajax endpoint called.
        if (!isPublicHttpUrl(iframeUrl)) return@safeApiCall
        var document: Document? = iframeDocument
        val foundIv = iv ?: (document ?: (getPublic(iframeUrl)
            ?: return@safeApiCall).document.also { document = it })
            .select("""div.wrapper[class*=container]""")
            .attr("class").split("-").lastOrNull() ?: return@safeApiCall
        val foundKey = secretKey ?: getEncryptionKey(base64Decode(id) + foundIv) ?: return@safeApiCall
        val foundDecryptKey = secretDecryptKey ?: foundKey

        val url = Url(iframeUrl)
        // Audit-30 C#7: scheme and port were dropped, so an
        // iframe on :8443 (or plain http) sent encrypt-ajax
        // to https://host:443 — a different origin.
        val mainUrl = buildString {
            append(url.protocol.name).append("://").append(url.host)
            if (url.specifiedPort != 0 &&
                url.specifiedPort != url.protocol.defaultPort
            ) append(':').append(url.specifiedPort)
        }

        val encryptedId = cryptoHandler(id, foundIv, foundKey)
        val encryptRequestData = if (isUsingAdaptiveData) {
            // Only fetch the document if necessary
            val realDocument = document ?: (getPublic(iframeUrl)
                ?: return@safeApiCall).document
            val dataEncrypted = realDocument.select("script[data-name='episode']").attr("data-value")
            val headers = cryptoHandler(dataEncrypted, foundIv, foundKey, false)
            // Audit-30 C#7: encryptedId is base64; raw in a
            // query, '+' decodes as space server-side and
            // '/'/'=' corrupt the parameter — intermittent
            // decrypt failures depending on the id bytes.
            "id=${encryptedId.encodeURLParameter()}" +
                "&alias=${id.encodeURLParameter()}&" +
                headers.substringAfter("&")
        } else {
            "id=${encryptedId.encodeURLParameter()}" +
                "&alias=${id.encodeURLParameter()}"
        }

        val jsonResponse = getPublic(
            "$mainUrl/encrypt-ajax.php?$encryptRequestData",
            headers = mapOf("X-Requested-With" to "XMLHttpRequest")
        ) ?: return@safeApiCall
        val dataencrypted = jsonResponse.parsedSafe<GogoJsonData>()?.data ?: return@safeApiCall
        val datadecrypted = cryptoHandler(dataencrypted, foundIv, foundDecryptKey, false)
        val sources = AppUtils.tryParseJson<GogoSources>(datadecrypted) ?: return@safeApiCall

        suspend fun invokeGogoSource(
            source: GogoSource,
            sourceCallback: (ExtractorLink) -> Unit,
        ) {
            val file = source.file?.takeIf { it.isNotBlank() } ?: return
            if (file.contains(".m3u8")) {
                M3u8Helper.generateM3u8(
                    mainApiName,
                    file,
                    mainUrl,
                    headers = mapOf("Origin" to "https://plyr.link"),
                ).forEach(sourceCallback)
            } else {
                sourceCallback.invoke(
                    newExtractorLink(
                        mainApiName,
                        mainApiName,
                        file,
                    ) {
                        this.referer = mainUrl
                        this.quality = getQualityFromName(source.label)
                    }
                )
            }
        }

        // Audit-23 #43: first bad m3u8 source cancelled valid
        // sources and the whole sourceBk list.
        suspend fun invokeSafe(source: GogoSource) {
            val file = source.file?.takeIf { it.isNotBlank() } ?: return
            if (!isPublicHttpUrl(file)) return // Audit-24 #5
            try {
                invokeGogoSource(source.copy(file = file), callback)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Error) { throw e } catch (_: Throwable) {
                // skip this source
            }
        }
        // Audit-27 (Sedang): 32 + 32 sources, each an m3u8
        // fetch, ran strictly sequentially. Bounded-
        // parallel across both lists.
        val allSources = (sources.source.orEmpty() +
            sources.sourceBk.orEmpty())
            .filter { !it.file.isNullOrBlank() }
            .take(64)
        allSources.amapLimited(8) { invokeSafe(it) }
    }

    @Serializable
    data class GogoSources(
        @JsonProperty("source") @SerialName("source") val source: List<GogoSource>?,
        @JsonProperty("sourceBk") @SerialName("sourceBk") val sourceBk: List<GogoSource>?,
    )

    @Serializable
    data class GogoSource(
        @JsonProperty("file") @SerialName("file") val file: String? = null,
        @JsonProperty("label") @SerialName("label") val label: String?,
        @JsonProperty("type") @SerialName("type") val type: String?,
        @JsonProperty("default") @SerialName("default") val default: String? = null,
    )

    @Serializable
    data class GogoJsonData(
        @JsonProperty("data") @SerialName("data") val data: String? = null,
    )
}
