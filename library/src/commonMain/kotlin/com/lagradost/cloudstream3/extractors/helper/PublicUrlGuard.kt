package com.lagradost.cloudstream3.extractors.helper

// Audit-23 #48: second-order URLs taken from remote page
// content (form actions, iframe srcs, JSON fields, playlist
// URLs) were fetched with no scheme/host guard, so a hostile
// or compromised host page could make the device POST/GET
// into its own LAN (router admin, STB services). This guard
// accepts only http/https URLs whose host is a public
// hostname or public IP literal. It cannot stop DNS
// rebinding (a public name resolving to a private address);
// that residual is accepted and documented.
internal fun isPublicHttpUrl(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    val trimmed = url.trim()
    val schemeEnd = trimmed.indexOf("://")
    if (schemeEnd <= 0) return false
    val scheme = trimmed.substring(0, schemeEnd).lowercase()
    if (scheme != "http" && scheme != "https") return false
    var authority = trimmed.substring(schemeEnd + 3)
        .substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.isEmpty()) return false
    // Audit-28 #1: WHATWG fetchers (Cronet/WebView, and
    // OkHttp for special schemes) treat a backslash as a
    // path separator, so "https://192.168.1.1\@example.com/"
    // is fetched from the LAN host while the authority
    // parse above reads the userinfo tail (example.com)
    // as the host and calls it public. A backslash
    // anywhere in the authority is never legitimate in a
    // second-order URL — reject the whole URL instead of
    // trying to guess which parser the fetcher uses.
    if (authority.contains('\\')) return false
    // userinfo
    val at = authority.lastIndexOf('@')
    if (at >= 0) authority = authority.substring(at + 1)
    val host: String = if (authority.startsWith("[")) {
        val close = authority.indexOf(']')
        if (close < 0) return false
        authority.substring(1, close)
    } else {
        authority.substringBefore(':')
    }.lowercase().trimEnd('.')
    if (host.isEmpty()) return false
    // Audit-24 #4: OkHttp strips tab/newline while parsing, so
    // "192.168.1<TAB>.1" would be fetched as the LAN address
    // while looking like a hostname here. Reject any control
    // or whitespace or zone-id marker inside the host.
    if (host.any { it <= ' ' || it == '%' || it == '\\' }) return false
    if (host == "localhost" || host.endsWith(".localhost")) return false
    if (host.endsWith(".local") || host.endsWith(".lan") ||
        host.endsWith(".home") || host.endsWith(".internal") ||
        host.endsWith(".intranet") || host.endsWith(".corp")
    ) return false

    // IPv6 literal. Audit-24 #4: expand the address fully —
    // the old prefix checks let the long form
    // [0:0:0:0:0:0:0:1], mapped [0:0:0:0:0:ffff:127.0.0.1]
    // and NAT64 [64:ff9b::a9fe:a9fe] through as "public".
    if (host.contains(':')) {
        val groups = expandIpv6(host) ?: return false
        val first = groups[0]
        // fe80::/10 link-local, fc00::/7 unique-local,
        // ff00::/8 multicast, 2001:db8::/32 documentation
        if (first in 0xfe80..0xfebf) return false
        if (first in 0xfc00..0xfdff) return false
        if (first in 0xff00..0xffff) return false
        if (first == 0x2001 && groups[1] == 0x0db8) return false
        // Audit-26 #48: fec0::/10 site-local (deprecated but
        // still routed on some LANs), 100::/64 discard-only,
        // 2001:2::/48 benchmarking, 3fff::/20 documentation,
        // 5f00::/16 SRv6 SIDs, and NAT64 local-use
        // 64:ff9b:1::/48 (embeds an IPv4 like the well-known
        // prefix below, but for local translation).
        if (first in 0xfec0..0xfeff) return false
        if (first == 0x0100 && groups[1] == 0 && groups[2] == 0 &&
            groups[3] == 0
        ) return false
        if (first == 0x2001 && groups[1] == 0x0002) return false
        if (first in 0x3fff..0x3fff && groups[1] < 0x1000) return false
        if (first == 0x5f00) return false
        if (first == 0x0064 && groups[1] == 0xff9b &&
            groups[2] == 0x0001
        ) return false
        // Audit-25 #42: Teredo 2001:0000::/32 and 6to4
        // 2002::/16 tunnel an embedded IPv4 (Teredo's is
        // XOR-obfuscated) — a LAN address in tunnel dress
        // is still a LAN address. Reject both prefixes.
        if (first == 0x2001 && groups[1] == 0x0000) return false
        if (first == 0x2002) return false
        // ::/96: unspecified, ::1 loopback and the deprecated
        // IPv4-compatible form ::a.b.c.d (Audit-29 #C3 —
        // [::127.0.0.1] passed as public because only ::1
        // itself was rejected; stacks that still honour the
        // compatible form route it to the embedded IPv4).
        // No public address lives in ::/96.
        if (groups.take(6).all { it == 0 }) return false
        // IPv4-translated ::ffff:0:a.b.c.d embeds an IPv4
        // the same way the mapped form below does.
        if (groups.take(4).all { it == 0 } &&
            groups[4] == 0xffff && groups[5] == 0
        ) {
            return isPublicIpv4(
                "${groups[6] shr 8}.${groups[6] and 0xff}." +
                    "${groups[7] shr 8}.${groups[7] and 0xff}"
            )
        }
        // IPv4-mapped ::ffff:a.b.c.d, any spelling
        if (groups.take(5).all { it == 0 } && groups[5] == 0xffff) {
            return isPublicIpv4(
                "${groups[6] shr 8}.${groups[6] and 0xff}." +
                    "${groups[7] shr 8}.${groups[7] and 0xff}"
            )
        }
        // NAT64 well-known prefix 64:ff9b::/96 embeds an IPv4
        if (first == 0x0064 && groups[1] == 0xff9b &&
            groups.subList(2, 6).all { it == 0 }
        ) {
            return isPublicIpv4(
                "${groups[6] shr 8}.${groups[6] and 0xff}." +
                    "${groups[7] shr 8}.${groups[7] and 0xff}"
            )
        }
        return true
    }

    // Numeric host forms: dotted quad, or a single integer /
    // hex value some resolvers accept as an address.
    val parts = host.split('.')
    val allNumeric = parts.all { part ->
        part.isNotEmpty() && (part.all { it.isDigit() } ||
            (part.startsWith("0x") && part.length > 2 &&
                part.substring(2).all { it in '0'..'9' || it in 'a'..'f' }))
    }
    if (allNumeric) {
        if (parts.size != 4) return false
        return isPublicIpv4(host)
    }

    // Bare hostname without a dot is a LAN name, not public.
    if (!host.contains('.')) return false
    return true
}

// Expand an IPv6 literal to its 8 hextets, or null when the
// spelling is not a valid address (embedded dotted IPv4 in
// the last 32 bits is supported).
private fun expandIpv6(host: String): List<Int>? {
    var h = host
    // Embedded IPv4 tail: rewrite as two hextets.
    if (h.contains('.')) {
        val idx = h.lastIndexOf(':')
        if (idx < 0) return null
        val octets = h.substring(idx + 1).split('.')
            .map { it.toIntOrNull() ?: return null }
        if (octets.size != 4 || octets.any { it !in 0..255 }) return null
        val hi = (octets[0] shl 8) or octets[1]
        val lo = (octets[2] shl 8) or octets[3]
        h = h.substring(0, idx + 1) + hi.toString(16) + ":" + lo.toString(16)
    }
    val halves = h.split("::")
    if (halves.size > 2) return null
    fun parsePart(part: String): List<Int>? {
        if (part.isEmpty()) return emptyList()
        return part.split(':').map {
            if (it.isEmpty() || it.length > 4) return null
            it.toIntOrNull(16) ?: return null
        }
    }
    val left = parsePart(halves[0]) ?: return null
    if (halves.size == 1) {
        return if (left.size == 8) left else null
    }
    val right = parsePart(halves[1]) ?: return null
    val missing = 8 - left.size - right.size
    if (missing < 1) return null
    return left + List(missing) { 0 } + right
}

private fun isPublicIpv4(host: String): Boolean {
    val octets = host.split('.').map { part ->
        val value = when {
            part.startsWith("0x") -> part.substring(2).toIntOrNull(16)
            part.length > 1 && part.startsWith("0") ->
                part.toIntOrNull(8) ?: part.toIntOrNull()
            else -> part.toIntOrNull()
        } ?: return false
        if (value !in 0..255) return false
        value
    }
    if (octets.size != 4) return false
    val (a, b) = octets[0] to octets[1]
    return when {
        a == 0 -> false                       // 0.0.0.0/8
        a == 10 -> false                      // private
        a == 127 -> false                     // loopback
        a == 169 && b == 254 -> false         // link-local
        a == 172 && b in 16..31 -> false      // private
        a == 192 && b == 168 -> false         // private
        a == 192 && b == 0 -> false           // 192.0.0.0/24 + TEST-NET-1
        a == 198 && b == 51 -> false          // TEST-NET-2
        a == 203 && b == 0 -> false           // TEST-NET-3
        a == 198 && b in 18..19 -> false      // benchmarking
        a == 100 && b in 64..127 -> false     // CGNAT shared
        a >= 224 -> false                     // multicast/reserved
        else -> true
    }
}

// Audit-24 #22: relative/protocol-relative second-order
// URLs were dropped by the guard instead of resolved
// against the page they came from. Resolve, then vet.
internal fun resolvePublicHttpUrl(candidate: String?, base: String): String? {
    val raw = candidate?.trim()?.takeIf { it.isNotBlank() } ?: return null
    // Audit-28 #1: same backslash-authority veto as
    // isPublicHttpUrl, applied BEFORE resolution — the
    // resolver and the eventual fetcher may disagree on
    // which side of the backslash is the host.
    val rawAuthority = when {
        raw.contains("://") -> raw.substringAfter("://")
        raw.startsWith("//") -> raw.substring(2)
        else -> null
    }?.substringBefore('/')?.substringBefore('?')
        ?.substringBefore('#')
    if (rawAuthority?.contains('\\') == true) return null
    if (raw.contains("://") &&
        !raw.startsWith("http://", ignoreCase = true) &&
        !raw.startsWith("https://", ignoreCase = true)
    ) return null
    // Audit-26 #85: dot segments, query-only and
    // protocol-relative references were concatenated raw
    // ("../x" stayed in the path, "?q" appended after the
    // file name, "//host" forced https). RFC 3986 resolve.
    val resolved = try {
        com.lagradost.cloudstream3.utils.HlsPlaylistParser.UrlUtil
            .resolveToUrl(base, raw).toString()
    } catch (e: Exception) {
        return null
    }
    return resolved.takeIf { isPublicHttpUrl(it) }
}

// Audit-24 #6: the guard above only vetted the FIRST url;
// app.get then followed redirects anywhere, including into
// the LAN. getPublic follows redirects manually (max 5),
// re-checking every hop, and returns null when a hop leaves
// the public internet.
// Audit-26 #47: credential headers belong to the host
// they were minted for; a redirect (or a playlist entry)
// to another host must not receive them. Referer/User-Agent
// stay — CDNs commonly require them cross-host.
internal fun headersForTarget(
    headers: Map<String, String>,
    originUrl: String?,
    targetUrl: String,
): Map<String, String> {
    if (headers.isEmpty() || originUrl == null) return headers
    // Audit-30 C#1: identity is host AND effective port.
    // Audit-27 stripped the port so an explicit :443 kept
    // credentials, but that also kept them for
    // https://example.com -> https://example.com:8443, a
    // different service on the same host (shared hosting,
    // a tenant's dev server) that never minted them.
    // Normalise the default port instead of dropping it.
    fun originOf(u: String): String? {
        val scheme = u.substringBefore("://", "").lowercase()
        val afterScheme = u.substringAfter("://", "")
        if (afterScheme.isEmpty() ||
            (scheme != "http" && scheme != "https")
        ) return null
        // Audit-28 #1: a backslash ends the authority for
        // WHATWG fetchers, so it ends it here too —
        // otherwise "https://evil\\@public.example" read
        // as the public host and kept its credentials.
        val authority = afterScheme.substringBefore('/')
            .substringBefore('\\')
            .substringBefore('?').substringBefore('#')
            .substringAfterLast('@').lowercase()
        val host: String
        val portText: String?
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close < 0) return null
            host = authority.substring(0, close + 1)
            val rest = authority.substring(close + 1)
            portText = when {
                rest.isEmpty() -> null
                rest.startsWith(":") -> rest.substring(1)
                else -> return null
            }
        } else {
            host = authority.substringBefore(':').trimEnd('.')
            portText = if (':' in authority) {
                authority.substringAfter(':')
            } else null
        }
        if (host.isEmpty()) return null
        val defaultPort = if (scheme == "https") 443 else 80
        val port = when {
            portText.isNullOrEmpty() -> defaultPort
            else -> portText.toIntOrNull()
                ?.takeIf { it in 1..65535 } ?: return null
        }
        return "$host:$port"
    }
    val origin = originOf(originUrl)
    val target = originOf(targetUrl)
    // Audit-29 C#7: an https -> http hop to the SAME host
    // still puts credentials on the wire in plaintext, and
    // an unparseable origin/target used to fail open with
    // every header intact. Both now strip like a cross-host
    // hop; only same-host without downgrade keeps headers.
    val downgrade = originUrl.startsWith("https://", ignoreCase = true) &&
        targetUrl.startsWith("http://", ignoreCase = true)
    if (origin != null && origin == target && !downgrade) return headers
    // Audit-27 (Sedang): the sensitive list named only
    // four headers; session/CSRF/API-token spellings rode
    // cross-host. Match the known names plus any header
    // whose name advertises a token/secret/password/key.
    // Referer/User-Agent still stay (CDNs require them).
    val sensitive = setOf(
        "authorization", "cookie", "proxy-authorization",
        "x-api-key", "api-key", "apikey", "x-auth-token",
        "x-access-token", "x-session-id", "x-session-token",
        "x-csrf-token", "x-xsrf-token", "csrf-token",
        "x-amz-security-token", "x-goog-api-key",
        "private-token", "x-private-token", "x-website-token",
    )
    return headers.filterKeys { key ->
        val lower = key.lowercase()
        lower !in sensitive &&
            !lower.contains("token") &&
            !lower.contains("secret") &&
            !lower.contains("password") &&
            !lower.contains("api-key") &&
            !lower.contains("apikey") &&
            // Audit-29 C#7: X-Session, SessionId, Auth,
            // X-Cookie and CSRF spellings rode cross-host.
            !lower.contains("auth") &&
            !lower.contains("session") &&
            !lower.contains("cookie") &&
            !lower.contains("csrf") &&
            !lower.contains("xsrf") &&
            !lower.contains("credential")
    }
}

internal suspend fun getPublic(
    url: String,
    headers: Map<String, String> = emptyMap(),
    referer: String? = null,
): com.lagradost.nicehttp.NiceResponse? {
    var current = url
    var currentHeaders = headers
    repeat(6) {
        if (!isPublicHttpUrl(current)) return null
        val response = com.lagradost.cloudstream3.app.get(
            current,
            headers = currentHeaders,
            referer = referer,
            allowRedirects = false,
        )
        if (response.code !in 300..399) return response
        val location = response.headers["Location"]?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return response
        // Fragment-only Location = same resource; following
        // it would loop until the hop cap.
        if (location.startsWith("#")) return response
        // Audit-27 (Sedang): the redirect response body was
        // never closed before the next hop — each hop held
        // its connection out of the pool until GC, and a
        // chain of redirects could starve it. The caller
        // owns (and closes) only the final response.
        response.body.close()
        val previous = current
        // Audit-26 #85: RFC 3986 relative resolution (see
        // resolvePublicHttpUrl) — ../, ./, ?query, //host
        // inheriting the scheme, uppercase scheme/host.
        current = try {
            com.lagradost.cloudstream3.utils.HlsPlaylistParser.UrlUtil
                .resolveToUrl(current, location).toString()
        } catch (e: Exception) {
            return null
        }
        if (!isPublicHttpUrl(current)) return null
        currentHeaders = headersForTarget(currentHeaders, previous, current)
    }
    return null
}
