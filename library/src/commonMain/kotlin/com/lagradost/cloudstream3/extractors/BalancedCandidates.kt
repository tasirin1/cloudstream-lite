package com.lagradost.cloudstream3.extractors

// Audit-23 #46: extract the balanced JSON value starting
// at the first opener, respecting string literals — the
// old substringBefore(";")/("]") cut inside titles/URLs.
// Audit-24 #19: every opener position is a candidate —
// the first "{" may belong to unrelated text, and
// single-quoted strings must not skew the depth count.
internal fun extractBalancedCandidates(
    text: String, open: Char, close: Char
): List<String> {
    val results = mutableListOf<String>()
    var from = 0
    while (results.size < 8) {
        val start = text.indexOf(open, from)
        if (start < 0) break
        var depth = 0
        var quote: Char? = null
        var escaped = false
        var end = -1
        for (i in start until text.length) {
            val c = text[i]
            val q = quote
            if (q != null) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == q) quote = null
            } else when (c) {
                '"', '\'' -> quote = c
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) {
                        end = i
                        break
                    }
                }
            }
        }
        if (end < 0) break
        results.add(text.substring(start, end + 1))
        from = end + 1
    }
    return results
}
