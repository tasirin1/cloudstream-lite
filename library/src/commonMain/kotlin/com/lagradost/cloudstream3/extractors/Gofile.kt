package com.lagradost.cloudstream3.extractors

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.getQualityFromPLabel
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.round

// Audit-3 #46: constant regexes hoisted out of function bodies;
// they were recompiled on every call.
private val hoistedRegex1 = Regex("/(?:\\?c=|d/)([\\da-zA-Z-]+)")
private val hoistedRegex2 = Regex("""appdata\.wt\s*=\s*[\"']([^\"']+)[\"']""")


open class Gofile : ExtractorApi() {
    override val name = "Gofile"
    override val mainUrl = "https://gofile.io"
    override val requiresReferer = false
    private val mainApi = "https://api.gofile.io"

    // Audit-27 (Sedang): every getUrl created a fresh
    // guest account (POST /accounts) and re-fetched
    // config.js for the website token — two extra round
    // trips and a new account per file. Cache the pair
    // process-wide for an hour; a failed contents call
    // invalidates and retries once with a fresh account.
    private data class CachedAccount(
        val token: String,
        val websiteToken: String,
        val fetchedAtMs: Long,
    )

    companion object {
        private val accountMutex = Mutex()
        @kotlin.concurrent.Volatile
        private var cachedAccount: CachedAccount? = null
        private const val ACCOUNT_TTL_MS = 60L * 60 * 1000
        private val startMark =
            kotlin.time.TimeSource.Monotonic.markNow()

        private fun nowMs(): Long =
            startMark.elapsedNow().inWholeMilliseconds
    }

    private suspend fun account(forceRefresh: Boolean): CachedAccount? {
        val now = nowMs()
        cachedAccount?.takeIf {
            !forceRefresh && now - it.fetchedAtMs < ACCOUNT_TTL_MS
        }?.let { return it }
        return accountMutex.withLock {
            val nowLocked = nowMs()
            cachedAccount?.takeIf {
                !forceRefresh &&
                    nowLocked - it.fetchedAtMs < ACCOUNT_TTL_MS
            }?.let { return@withLock it }
            val token = app.post("$mainApi/accounts")
                .parsedSafe<AccountResponse>()?.data?.token
                ?: return@withLock null
            val globalRes = app.get("$mainUrl/dist/js/config.js").text
            val wt = hoistedRegex2.find(globalRes)
                ?.groupValues?.get(1) ?: return@withLock null
            CachedAccount(token, wt, nowLocked).also {
                cachedAccount = it
            }
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val id = hoistedRegex1.find(url)?.groupValues?.get(1) ?: return

        suspend fun fetchChildren(
            account: CachedAccount,
        ): Map<String, GofileFile>? {
            val headers = mapOf(
                "Authorization" to "Bearer ${account.token}",
                "X-Website-Token" to account.websiteToken,
            )
            return app.get(
                "$mainApi/contents/$id?contentFilter=&page=1&pageSize=1000&sortField=name&sortDirection=1",
                headers = headers
            ).parsedSafe<GofileResponse>()?.data?.children
        }

        var account = account(forceRefresh = false) ?: return
        var childrenMap = fetchChildren(account)
        if (childrenMap == null) {
            // Cached guest account may have expired.
            account = account(forceRefresh = true) ?: return
            childrenMap = fetchChildren(account) ?: return
        }
        val token = account.token
        for ((_, file) in childrenMap) {
            if (file.link.isNullOrEmpty() || file.type != "file") continue
            val fileName = file.name ?: ""
            val size = file.size ?: 0L
            val formattedSize = formatBytes(size)

            callback.invoke(
                newExtractorLink(
                    "Gofile",
                    "[Gofile] $fileName [$formattedSize]",
                    file.link,
                    ExtractorLinkType.VIDEO,
                ) {
                    this.quality = getQualityFromPLabel(fileName)
                    // Audit-27 (Sedang): the account cookie
                    // was attached whatever host the API
                    // named; scope it to gofile hosts.
                    val linkHost = file.link
                        .substringAfter("://", "")
                        .substringBefore('/').substringBefore('\\')
                        .substringBefore(':')
                        .lowercase()
                    if (linkHost == "gofile.io" ||
                        linkHost.endsWith(".gofile.io")
                    ) {
                        this.headers =
                            mapOf("Cookie" to "accountToken=$token")
                    }
                }
            )
        }
    }

    private fun roundTo2Decimals(value: Double): String {
        val rounded = round(value * 100) / 100.0
        val intPart = rounded.toLong()
        val decPart = round((rounded - intPart) * 100).toLong()
        return "$intPart.${decPart.toString().padStart(2, '0')}"
    }

    private fun formatBytes(bytes: Long): String {
        val mb = 1024L * 1024
        val gb = mb * 1024
        return when {
            bytes < gb -> "${roundTo2Decimals(bytes.toDouble() / mb)} MB"
            else -> "${roundTo2Decimals(bytes.toDouble() / gb)} GB"
        }
    }

    @Serializable
    data class AccountResponse(
        @JsonProperty("data") @SerialName("data") val data: AccountData? = null,
    )

    @Serializable
    data class AccountData(
        @JsonProperty("token") @SerialName("token") val token: String? = null,
    )

    @Serializable
    data class GofileResponse(
        @JsonProperty("data") @SerialName("data") val data: GofileData? = null,
    )

    @Serializable
    data class GofileData(
        @JsonProperty("children") @SerialName("children") val children: Map<String, GofileFile>? = null,
    )

    @Serializable
    data class GofileFile(
        @JsonProperty("type") @SerialName("type") val type: String? = null,
        @JsonProperty("name") @SerialName("name") val name: String? = null,
        @JsonProperty("link") @SerialName("link") val link: String? = null,
        @JsonProperty("size") @SerialName("size") val size: Long? = 0L,
    )
}
