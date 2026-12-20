package com.lagradost.cloudstream3.utils

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64Decode
import com.lagradost.cloudstream3.utils.StringUtils.decodeUrl
import com.lagradost.nicehttp.NiceResponse
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException

// Code heavily based on unshortenit.py form kodiondemand /addon

object ShortLink {
    data class ShortUrl(
        val regex: Regex,
        val type: String,
        val function: suspend (String) -> String,
    ) {
        constructor(regex: String, type: String, function: suspend (String) -> String) : this(
            Regex(regex),
            type,
            function
        )

        // Audit-25 #36: the pattern names a HOST, so anchor it
        // to the whole host (subdomains allowed). Unanchored,
        // adf.ly.evil.example, eviladf.ly and even
        // example.com/adf.ly all counted as short links and
        // were sent to the unshortener.
        private val hostRegex =
            Regex("^(?:[^.]+\\.)*(?:${regex.pattern})$", RegexOption.IGNORE_CASE)

        internal fun matchesHost(host: String): Boolean = hostRegex.matches(host)
    }

    private val adflyRegex =
        """adf\.ly|j\.gs|q\.gs|u\.bb|ay\.gy|atominik\.com|tinyium\.com|microify\.com|threadsphere\.bid|clearload\.bid|activetect\.net|swiftviz\.net|briskgram\.net|activetect\.net|stoodsef\.com|baymaleti\.net|thouth\.net|uclaut\.net|gloyah\.net|larati\.net|scuseami\.net"""
    private val linkupRegex = """linkup\.pro|buckler\.link"""
    private val linksafeRegex = """linksafe\.cc"""
    private val nuovoIndirizzoRegex = """mixdrop\.nuovoindirizzo\.com"""
    private val nuovoLinkRegex = """nuovolink\.com"""
    private val uprotRegex = """uprot\.net"""
    private val davisonbarkerRegex = """davisonbarker\.pro|lowrihouston\.pro"""
    private val isecureRegex = """isecure\.link"""

    private val shortList = listOf(
        ShortUrl(adflyRegex, "adfly", ::unshortenAdfly),
        ShortUrl(linkupRegex, "linkup", ::unshortenLinkup),
        ShortUrl(linksafeRegex, "linksafe", ::unshortenLinksafe),
        ShortUrl(nuovoIndirizzoRegex, "nuovoindirizzo", ::unshortenNuovoIndirizzo),
        ShortUrl(nuovoLinkRegex, "nuovolink", ::unshortenNuovoLink),
        ShortUrl(uprotRegex, "uprot", ::unshortenUprot),
        ShortUrl(davisonbarkerRegex, "uprot", ::unshortenDavisonbarker),
        ShortUrl(isecureRegex, "isecure", ::unshortenIsecure),
    )

    private fun hostOf(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        // Schemeless input ("adf.ly/abc") parses with a
        // default host in ktor, so prepend a scheme first.
        val withScheme =
            if ("://" in trimmed) trimmed else "https://$trimmed"
        val host = runCatching { Url(withScheme).host }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
        return host?.lowercase()
    }

    fun isShortLink(url: String): Boolean {
        val host = hostOf(url) ?: return false
        return shortList.any { it.matchesHost(host) }
    }

    suspend fun unshorten(url: String, type: String? = null): String {
        var currentUrl = url

        val visitedUrls = mutableSetOf<String>()
        var count = 10
        var first = true
        while (!visitedUrls.contains(currentUrl) && count > 0) {
            visitedUrls += currentUrl
            count -= 1

            // Audit-25 #36: an explicit type selects the
            // handler for the FIRST hop only — reapplying it to
            // every redirect result mangled the destination,
            // and a regex hit on a later hop could also steal
            // the first hop from the requested type. Malformed
            // input or a failing handler returns the URL as-is
            // instead of crashing the caller.
            val handler = if (first && type != null) {
                shortList.firstOrNull { it.type == type }
            } else {
                val domain = hostOf(currentUrl) ?: break
                shortList.firstOrNull { it.matchesHost(domain) }
            } ?: break
            first = false
            val next = try {
                handler.function(currentUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return currentUrl.trim()
            }
            if (next.isBlank()) break
            currentUrl = next
        }
        return currentUrl.trim()
    }

    suspend fun unshortenAdfly(url: String): String {
        val html = app.get(url).text
        val ysmm = Regex("""var ysmm =.*;?""").find(html)?.value ?: return url
        if (ysmm.isNotEmpty()) {
            var left = ""
            var right = ""

            for (c in ysmm.replace(Regex("""var ysmm = '|';"""), "").chunked(2)
                .dropLastWhile { it.length == 1 }) {
                left += c[0]
                right = c[1] + right
            }
            val encodedUrl = (left + right).toMutableList()
            val numbers =
                encodedUrl.mapIndexed { i, n -> Pair(i, n) }.filter { it.second.isDigit() }
            for (el in numbers.chunked(2).dropLastWhile { it.size == 1 }) {
                val xor = (el[0].second).code.xor(el[1].second.code)
                if (xor < 10) {
                    encodedUrl[el[0].first] = xor.digitToChar()
                }
            }

            val encodedByteArray = encodedUrl.map { it.code.toByte() }.toByteArray()
            var decodedUrl = base64Decode(encodedByteArray.decodeToString()).dropLast(16).drop(16)
            if (Regex("""go\.php\?u=""").find(decodedUrl) != null) {
                decodedUrl = base64Decode(decodedUrl.replace(Regex("""(.*?)u="""), ""))
            }

            return decodedUrl
        } else {
            return url
        }
    }

    suspend fun unshortenLinkup(url: String): String {
        var r: NiceResponse? = null
        var url = url
        when {
            url.contains("/tv/") -> url = url.replace("/tv/", "/tva/")
            url.contains("delta") -> url = url.replace("/delta/", "/adelta/")
            (url.contains("/ga/") || url.contains("/ga2/")) -> url =
                runCatching { base64Decode(url.split('/').last()).trim() }
                    .getOrElse { url }

            url.contains("/speedx/") -> url =
                url.replace("http://linkup.pro/speedx", "http://speedvideo.net")

            else -> {
                r = app.get(url, allowRedirects = true)
                url = r.url
                val link =
                    Regex("<iframe[^<>]*src=\\'([^'>]*)\\'[^<>]*>").find(r.text)?.groupValues?.get(1)
                        ?: Regex("""action="(?:[^/]+.*?/[^/]+/([a-zA-Z0-9_]+))">""").find(r.text)?.groupValues?.get(1)
                        ?: Regex("""href","((.|\\n)*?)"""").findAll(r.text)
                            .elementAtOrNull(1)?.groupValues?.get(1)

                if (link != null) {
                    url = link
                }
            }
        }

        val short = Regex("""^https?://.*?(https?://.*)""").find(url)?.groupValues?.get(1)
        if (short != null) {
            url = short
        }
        if (r == null) {
            r = app.get(
                url,
                allowRedirects = false
            )
            if (r.headers["location"] != null) {
                url = r.headers["location"].toString()
            }
        }
        if (url.contains("snip.")) {
            if (url.contains("out_generator")) {
                url = Regex("url=(.*)\$").find(url)?.groupValues?.get(1) ?: url
            } else if (url.contains("/decode/")) {
                url = app.get(url, allowRedirects = true).url
            }
        }
        return url
    }

    fun unshortenLinksafe(url: String): String {
        if (!url.contains("?url=")) return url
        return runCatching { base64Decode(url.split("?url=").last()) }
            .getOrElse { url }
            .takeIf { it.isNotBlank() } ?: url
    }

    suspend fun unshortenNuovoIndirizzo(url: String): String {
        val soup = app.get(url, allowRedirects = true)
        val header = soup.headers["refresh"]
        val link: String = if (header != null) {
            header.substringAfter("=")
        } else {
            "non trovato"
        }
        return link
    }

    suspend fun unshortenNuovoLink(url: String): String {
        return app.get(url, allowRedirects = true).document.selectFirst("a")?.attr("href") ?: url

    }

    suspend fun unshortenUprot(url: String): String {
        val page = app.get(url).text
        Regex("""<a[^>]+href="([^"]+)".*Continue""").findAll(page)
            .map { it.value.replace("""<a href="""", "") }
            .toList().forEach { link ->
                if ((link.contains("https://maxstream.video") || link.contains("https://uprot.net")) && link != url) {
                    return link
                }
            }
        return url
    }

    fun unshortenDavisonbarker(url: String): String {
        if (!url.contains("dest=")) return url
        return runCatching { url.substringAfter("dest=").decodeUrl() }
            .getOrElse { url }
            .takeIf { it.isNotBlank() } ?: url
    }

    suspend fun unshortenIsecure(url: String): String {
        val doc = app.get(url).document
        return doc.selectFirst("iframe")?.attr("src")?.trim() ?: url
    }
}
