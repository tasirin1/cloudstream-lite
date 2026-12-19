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
    if (host == "localhost" || host.endsWith(".localhost")) return false
    if (host.endsWith(".local") || host.endsWith(".lan") ||
        host.endsWith(".home") || host.endsWith(".internal") ||
        host.endsWith(".intranet") || host.endsWith(".corp")
    ) return false

    // IPv6 literal
    if (host.contains(':')) {
        val h = host.substringBefore('%')
        if (h == "::1" || h == "::") return false
        val first = h.substringBefore(':').toIntOrNull(16) ?: return false
        // fe80::/10 link-local, fc00::/7 unique-local,
        // ff00::/8 multicast, 2001:db8::/32 documentation
        if (first in 0xfe80..0xfebf) return false
        if (first in 0xfc00..0xfdff) return false
        if (first in 0xff00..0xffff) return false
        if (h.startsWith("2001:db8:") || h == "2001:db8::") return false
        // IPv4-mapped ::ffff:a.b.c.d
        if (h.startsWith("::ffff:")) {
            return isPublicIpv4(h.substringAfter("::ffff:"))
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
