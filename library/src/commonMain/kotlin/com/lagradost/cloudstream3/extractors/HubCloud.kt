package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.extractors.helper.isPublicHttpUrl
import com.lagradost.cloudstream3.extractors.helper.resolvePublicHttpUrl
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.getQualityFromPLabel
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import io.ktor.http.Url

class HubCloud : ExtractorApi() {
    override val name = "Hub-Cloud"
    override val mainUrl = "https://hubcloud.*"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val tag = "HubCloud"
        val realUrl = url.takeIf {
            try { Url(it); true } catch (e: Exception) { Log.e(tag, "Invalid URL: ${e::class.simpleName}"); false }
        } ?: return

        // Audit-28 #4: the #download href is second-order
        // page content and was followed unchecked — an
        // absolute LAN href made the device fetch its own
        // router/STB. Resolve it against the page and vet
        // it with the public guard before following, like
        // every button href below. The entry URL itself
        // must be public too (this extractor only matches
        // public hubcloud hosts).
        if (!isPublicHttpUrl(realUrl)) return
        val href = try {
            if ("hubcloud.php" in realUrl) {
                realUrl
            } else {
                val rawHref = app.get(realUrl).document
                    .select("#download").attr("href")
                resolvePublicHttpUrl(rawHref, realUrl) ?: ""
            }
        } catch (e: Exception) {
            Log.e(tag, "Failed to extract href: ${e::class.simpleName}")
            ""
        }

        if (href.isBlank()) {
            Log.w(tag, "No valid href found")
            return
        }

        val document = app.get(href).document
        val size = document.selectFirst("i#size")?.text().orEmpty()
        val header = document.selectFirst("div.card-header")?.text().orEmpty()

        val headerDetails = cleanTitle(header)

        val labelExtras = buildString {
            if (headerDetails.isNotEmpty()) append("[$headerDetails]")
            if (size.isNotEmpty()) append("[$size]")
        }
        val quality = getQualityFromPLabel(header, Qualities.P2160.value)

        document.select("div.card-body h2 a.btn")
            .filter { resolvePublicHttpUrl(it.attr("href"), href) != null }
            .take(64).amap { element ->
            val link = resolvePublicHttpUrl(element.attr("href"), href) ?: return@amap
            // Audit-10 #20: attr() returns "" when a server
            // button has no href (offline/removed slot) — all
            // branches below published it unchecked, producing
            // dead links. Skip the button entirely.
            if (link.isBlank()) return@amap
            // Audit-24 #5: every branch publishes or fetches this
            // second-order href; guard once for all of them.
            if (!isPublicHttpUrl(link)) return@amap
            val text = element.text()

            when {
                text.contains("FSL Server", ignoreCase = true) -> {
                    callback.invoke(
                        newExtractorLink(
                            "$referer [FSL Server]",
                            "$referer [FSL Server] $labelExtras",
                            link,
                        ) { this.quality = quality }
                    )
                }

                text.contains("Download File", ignoreCase = true) -> {
                    callback.invoke(
                        newExtractorLink(
                            "$referer",
                            "$referer $labelExtras",
                            link,
                        ) { this.quality = quality }
                    )
                }

                text.contains("BuzzServer", ignoreCase = true) -> {
                    // Audit-23 #43: one failing BuzzServer button
                    // cancelled the whole amap, including valid
                    // FSL links from sibling buttons.
                    if (!isPublicHttpUrl(link)) return@amap
                    val buzzResp = try {
                        app.get("$link/download", referer = link, allowRedirects = false)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Error) { throw e } catch (_: Throwable) {
                        return@amap
                    }
                    val dlink = resolvePublicHttpUrl(
                        buzzResp.headers["hx-redirect"], link
                    )
                    if (dlink != null) {
                        callback.invoke(
                            newExtractorLink(
                                "$referer [BuzzServer]",
                                "$referer [BuzzServer] $labelExtras",
                                dlink,
                            ) { this.quality = quality }
                        )
                    } else {
                        Log.w(tag, "BuzzServer: No redirect")
                    }
                }

                text.contains("pixeldra", ignoreCase = true) || text.contains("pixel", ignoreCase = true) -> {
                    val baseUrlLink = getBaseUrl(link)
                    val finalURL = if (link.contains("download", true)) link
                    else "$baseUrlLink/api/file/${link.substringAfterLast("/")}?download"
                    // Audit-28 #4: the constructed API URL is
                    // published unchecked; vet it like the
                    // href it was built from.
                    if (!isPublicHttpUrl(finalURL)) return@amap

                    callback(
                        newExtractorLink(
                            "Pixeldrain",
                            "Pixeldrain $labelExtras",
                            finalURL
                        ) { this.quality = quality }
                    )
                }

                text.contains("S3 Server", ignoreCase = true) -> {
                    callback.invoke(
                        newExtractorLink(
                            "$referer S3 Server",
                            "$referer S3 Server $labelExtras",
                            link,
                        ) { this.quality = quality }
                    )
                }

                text.contains("FSLv2", ignoreCase = true) -> {
                    callback.invoke(
                        newExtractorLink(
                            "$referer FSLv2",
                            "$referer FSLv2 $labelExtras",
                            link,
                        ) { this.quality = quality }
                    )
                }

                text.contains("Mega Server", ignoreCase = true) -> {
                    callback.invoke(
                        newExtractorLink(
                            "$referer [Mega Server]",
                            "$referer [Mega Server] $labelExtras",
                            link,
                        ) { this.quality = quality }
                    )
                }
                
                else -> {
                    loadExtractor(link, "", subtitleCallback, callback)
                }
            }
        }
    }

    private fun getBaseUrl(url: String): String {
        return try {
            Url(url).let {
                // Audit-28 #4: keep an explicit port — the
                // pixeldrain API URL built from this base
                // silently lost it.
                val port = if (it.port > 0) ":${it.port}" else ""
                "${it.protocol.name}://${it.host}$port"
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun cleanTitle(title: String): String {
        val parts = title.split(".", "-", "_")

        val qualityTags = listOf(
            "WEBRip", "WEB-DL", "WEB", "BluRay", "HDRip", "DVDRip", "HDTV",
            "CAM", "TS", "R5", "DVDScr", "BRRip", "BDRip", "DVD", "PDTV",
            "HD"
        )

        val audioTags = listOf(
            "AAC", "AC3", "DTS", "MP3", "FLAC", "DD5", "EAC3", "Atmos"
        )

        val subTags = listOf(
            "ESub", "ESubs", "Subs", "MultiSub", "NoSub", "EnglishSub", "HindiSub"
        )

        val codecTags = listOf(
            "x264", "x265", "H264", "HEVC", "AVC"
        )

        val startIndex = parts.indexOfFirst { part ->
            qualityTags.any { tag -> part.contains(tag, ignoreCase = true) }
        }

        val endIndex = parts.indexOfLast { part ->
            subTags.any { tag -> part.contains(tag, ignoreCase = true) } ||
                    audioTags.any { tag -> part.contains(tag, ignoreCase = true) } ||
                    codecTags.any { tag -> part.contains(tag, ignoreCase = true) }
        }

        return if (startIndex != -1 && endIndex != -1 && endIndex >= startIndex) {
            parts.subList(startIndex, endIndex + 1).joinToString(".")
        } else if (startIndex != -1) {
            parts.subList(startIndex, parts.size).joinToString(".")
        } else {
            parts.takeLast(3).joinToString(".")
        }
    }
}
