package com.lagradost.cloudstream3.utils

import com.lagradost.cloudstream3.base64Decode
import com.lagradost.cloudstream3.extractors.helper.getPublic
import com.lagradost.cloudstream3.extractors.helper.resolvePublicHttpUrl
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
        // Audit-27 (Rendah): bound input before regex work.
        if (url.length > 8192) return url.trim()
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
            // Audit-26 #10: vet every hop result before it is
            // fetched or returned — a shortener page could
            // hand back javascript:/file:/LAN destinations,
            // which then flowed to extractors/player unchecked.
            val vetted = vettedNext(next, currentUrl) ?: break
            currentUrl = vetted
        }
        return currentUrl.trim()
    }

    private fun vettedNext(next: String, current: String): String? {
        val trimmed = next.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.contains("://") &&
            !trimmed.startsWith("http://", true) &&
            !trimmed.startsWith("https://", true)
        ) return null
        // Audit-27 (Rendah): embedded credentials in a
        // shortener destination are never legitimate here.
        val authority = trimmed.substringAfter("://", "")
            .substringBefore('/').substringBefore('\\')
            .substringBefore('?')
        if (authority.contains('@')) return null
        val base = if ("://" in current) current else "https://$current"
        return resolvePublicHttpUrl(trimmed, base)
    }

    suspend fun unshortenAdfly(url: String): String {
        val html = (getPublic(url) ?: return url).text
        val ysmm = YSMM_REGEX.find(html)?.value ?: return url
        // Audit-30 C#2: ysmm comes from a remote page and the
        // deinterleave below concatenated strings per pair —
        // left += and right = c + right are both O(n^2), so a
        // hostile/broken adf.ly page with a megabyte ysmm
        // froze the extractor. A real ysmm is a few KB; cap
        // it, and build both halves in linear time (the right
        // half is collected forwards and reversed once).
        if (ysmm.length > 65_536) return url
        if (ysmm.isNotEmpty()) {
            val pairs = ysmm.replace(YSMM_STRIP_REGEX, "").chunked(2)
                .dropLastWhile { it.length == 1 }
            val left = StringBuilder(pairs.size)
            val rightReversed = StringBuilder(pairs.size)
            for (c in pairs) {
                left.append(c[0])
                rightReversed.append(c[1])
            }
            val encodedUrl =
                (left.toString() + rightReversed.reverse().toString())
                    .toMutableList()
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
            if (GO_PHP_REGEX.containsMatchIn(decodedUrl)) {
                decodedUrl = base64Decode(
                    decodedUrl.substringAfter("u=")
                )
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
                r = getPublic(url) ?: return url
                url = r.url
                // Audit-27 (Rendah): the old href pattern
                // ((.|\n)*?) backtracked per character on
                // large pages; [^"] is linear and equivalent.
                // The action pattern is length-bounded.
                val link =
                    IFRAME_SRC_REGEX.find(r.text)?.groupValues?.get(1)
                        ?: ACTION_REGEX.find(r.text)?.groupValues?.get(1)
                        ?: HREF_REGEX.findAll(r.text)
                            .elementAtOrNull(1)?.groupValues?.get(1)

                if (link != null) {
                    url = link
                }
            }
        }

        val short = EMBEDDED_URL_REGEX.find(url)?.groupValues?.get(1)
        if (short != null) {
            url = short
        }
        if (r == null) {
            // Audit-26 #10: this fetch targets a URL decoded
            // from the shortener page — public-guarded, with
            // redirects re-vetted per hop by getPublic.
            r = getPublic(url) ?: return url
            url = r.url
        }
        if (url.contains("snip.")) {
            if (url.contains("out_generator")) {
                url = url.substringAfter("url=", url)
            } else if (url.contains("/decode/")) {
                url = (getPublic(url) ?: return url).url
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
        val soup = getPublic(url) ?: return url
        val header = soup.headers["refresh"]
        val link: String = if (header != null) {
            header.substringAfter("=")
        } else {
            "non trovato"
        }
        return link
    }

    suspend fun unshortenNuovoLink(url: String): String {
        return (getPublic(url) ?: return url).document.selectFirst("a")?.attr("href") ?: url

    }

    suspend fun unshortenUprot(url: String): String {
        val page = (getPublic(url) ?: return url).text
        // Audit-27 (Rendah): .*Continue backtracked over
        // the whole page per anchor; bound the gap.
        CONTINUE_LINK_REGEX.findAll(page)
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
        val doc = (getPublic(url) ?: return url).document
        return doc.selectFirst("iframe")?.attr("src")?.trim() ?: url
    }

    private val YSMM_REGEX = Regex("""var ysmm =.*;?""")
    private val YSMM_STRIP_REGEX = Regex("""var ysmm = '|';""")
    private val GO_PHP_REGEX = Regex("""go\.php\?u=""")
    private val IFRAME_SRC_REGEX =
        Regex("<iframe[^<>]{0,1024}src=\\'([^'>]{0,2048})\\'[^<>]{0,1024}>")
    private val ACTION_REGEX =
        Regex("""action="(?:[^/]{1,512}/[^/]{1,512}/([a-zA-Z0-9_]{1,512}))">""")
    private val HREF_REGEX = Regex("""href","([^"]{0,8192})"""")
    private val EMBEDDED_URL_REGEX =
        Regex("""^https?://[^\s]{0,2048}?(https?://[^\s]{1,4096})""")
    private val CONTINUE_LINK_REGEX =
        Regex("""<a[^>]{0,1024}href="([^"]{1,2048})".{0,1024}Continue""")
}
