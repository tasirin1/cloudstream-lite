package com.lagradost.cloudstream3.utils

import com.lagradost.cloudstream3.mvvm.logError

// author: https://github.com/daarkdemon
class JsHunter(private val hunterJS: String) {

    /**
     * Detects whether the javascript is H.U.N.T.E.R coded.
     *
     * @return true if it's H.U.N.T.E.R coded.
     */
    fun detect(): Boolean {
        val regex = Regex("eval\\(function\\(h,u,n,t,e,r\\)")
        return regex.containsMatchIn(hunterJS)
    }

    /**
     * Unpack the javascript
     *
     * @return the javascript unhunt or null.
     */
    fun dehunt(): String? {
        // Audit-30 C#9: see JsUnpacker input bound.
        if (hunterJS.length > 8_000_000) return null
        try {
            val regex = Regex("""(?s)\}\("([^"]+)",[^,]+,\s*"([^"]+)",\s*(\d+),\s*(\d+)""")
            val match = regex.find(hunterJS)
            if (match != null && match.groupValues.size == 5) {
                val h = match.groupValues[1]
                val n = match.groupValues[2]
                val t = match.groupValues[3].toInt()
                val e = match.groupValues[4].toInt()
                return hunter(h, n, t, e)
            }
        } catch (e: Exception) {
            logError(e)
        }
        return null
    }

    // Audit-26 #52: the old hunter built result/s with +=
    // (quadratic copying), replaced chars one pass per
    // alphabet symbol, and duf allocated lists + pow() per
    // digit. One pass with StringBuilder and Horner.
    private fun hunter(h: String, n: String, t: Int, e: Int): String {
        if (e !in n.indices || e < 2) return ""
        val digitOf = HashMap<Char, Int>(n.length * 2)
        for (j in n.indices) digitOf[n[j]] = j
        val separator = n[e]
        val result = StringBuilder(h.length / 2 + 1)
        var i = 0
        while (i < h.length) {
            var value = 0L
            while (i < h.length && h[i] != separator) {
                val mapped = digitOf[h[i]]
                val digit = when {
                    mapped != null -> mapped
                    h[i] in '0'..'9' -> h[i] - '0'
                    h[i] in 'a'..'z' -> h[i] - 'a' + 10
                    h[i] in 'A'..'Z' -> h[i] - 'A' + 36
                    else -> -1
                }
                // Ignored digits still occupy a place, as in
                // the original pow() formulation.
                // Audit-30 C#9: an overlong digit run wrapped
                // the Long accumulator into a garbage char;
                // clamp once past any valid code point.
                if (value <= 2_000_000L) {
                    value = value * e +
                        if (digit in 0 until e) digit else 0
                }
                i++
            }
            result.append((value - t).toInt().toChar())
            i++ // separator (or past end)
            if (result.length > 16_000_000) break
        }
        return result.toString()
    }
}
