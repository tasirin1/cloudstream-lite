package com.lagradost.cloudstream3.utils

import com.lagradost.cloudstream3.mvvm.logError

// https://github.com/cylonu87/JsUnpacker
class JsUnpacker(packedJS: String?) {
    private var packedJS: String? = null

    /**
     * Detects whether the javascript is P.A.C.K.E.R. coded.
     *
     * @return true if it's P.A.C.K.E.R. coded.
     */
    fun detect(): Boolean {
        // Audit-25 #40: null input is simply not packed.
        // Audit-26 #51: no whole-script copy to strip spaces
        // and no per-call regex compile.
        val js = packedJS ?: return false
        return DETECT_REGEX.containsMatchIn(js)
    }

    /**
     * Unpack the javascript
     *
     * @return the javascript unpacked or null.
     */
    fun unpack(): String? {
        val js = packedJS ?: return null
        // Audit-30 C#9: the greedy payload group backtracks
        // quadratically over a huge non-matching script;
        // real packed embeds are far below this.
        if (js.length > 8_000_000) return null
        try {
            val match = UNPACK_REGEX.find(js)
            if (match != null && match.groupValues.size == 5) {
                val payload = match.groupValues[1].replace("\\'", "'")
                val radixStr = match.groupValues[2]
                val countStr = match.groupValues[3]
                val symtab = match.groupValues[4].split("|").toTypedArray()
                var radix = 36
                var count = 0
                try {
                    radix = radixStr.toIntOrNull() ?: radix
                } catch (_: Exception) {
                }
                try {
                    count = countStr.toIntOrNull() ?: 0
                } catch (_: Exception) {
                }
                if (symtab.size != count) {
                    throw Exception("Unknown p.a.c.k.e.r. encoding")
                }
                val unbase = Unbase(radix)
                // Audit-26 #51: setRange per word shifted the
                // whole tail every time — O(words x length) on
                // a packed script. Append into a fresh builder
                // in one pass, with an output cap (a tiny
                // symtab word repeated everywhere expands
                // multiplicatively).
                val decoded = StringBuilder(payload.length)
                var last = 0
                for (wordMatch in WORD_REGEX.findAll(payload)) {
                    val word = wordMatch.value
                    val x = unbase.unbase(word)
                    val value = if (x in symtab.indices) symtab[x] else null
                    if (!value.isNullOrEmpty()) {
                        decoded.append(payload, last, wordMatch.range.first)
                        decoded.append(value)
                        last = wordMatch.range.last + 1
                        if (decoded.length > MAX_UNPACKED) return null
                    }
                }
                decoded.append(payload, last, payload.length)
                if (decoded.length > MAX_UNPACKED) return null
                return decoded.toString()
            }
        } catch (e: Exception) {
            logError(e)
        }
        return null
    }

    private inner class Unbase(private val radix: Int) {
        private val ALPHABET_62 = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        private val ALPHABET_95 =
            " !\"#$%&\\'()*+,-./0123456789:;<=>?@ABCDEFGHIJKLMNOPQRSTUVWXYZ[\\\\]^_`abcdefghijklmnopqrstuvwxyz{|}~"
        private var alphabet: String? = null
        private var dictionary: HashMap<String, Int>? = null

        // Audit-25 #35: a word that is not a valid number in
        // this radix (an identifier the packer left alone, an
        // underscore, a character outside the alphabet, an
        // out-of-range radix) returns -1 and is left as-is by
        // the caller — it used to throw out of unpack() and
        // lose the whole script.
        fun unbase(str: String): Int {
            if (radix !in 2..95) return -1
            if (alphabet == null) {
                return str.toIntOrNull(radix) ?: -1
            }
            var ret = 0L
            for (c in str) {
                val digit = dictionary?.get(c.toString()) ?: return -1
                ret = ret * radix + digit
                if (ret > Int.MAX_VALUE) return -1
            }
            return ret.toInt()
        }

        init {
            if (radix > 36) {
                when {
                    radix < 62 -> alphabet = ALPHABET_62.substring(0, radix)
                    radix in 63..94 -> alphabet = ALPHABET_95.substring(0, radix)
                    radix == 62 -> alphabet = ALPHABET_62
                    radix == 95 -> alphabet = ALPHABET_95
                }
                dictionary = HashMap(95)
                for (i in 0 until alphabet!!.length) {
                    dictionary!![alphabet!!.substring(i, i + 1)] = i
                }
            }
        }
    }

    /**
     * @param packedJS javascript P.A.C.K.E.R. coded.
     */
    init {
        this.packedJS = packedJS
    }

    companion object {
        private val DETECT_REGEX =
            Regex("eval\\s*\\(\\s*function\\s*\\(\\s*p\\s*,\\s*a\\s*,\\s*c\\s*,\\s*k\\s*,\\s*e\\s*,\\s*[rd]")
        private val UNPACK_REGEX = Regex(
            """(?s)\}\s*\('(.*)',\s*(.*?),\s*(\d+),\s*'(.*?)'\.split\('\|'\)"""
        )
        private val WORD_REGEX = Regex("""\b[a-zA-Z0-9_]+\b""")
        private const val MAX_UNPACKED = 16_000_000
        val c = listOf(
            0x63, 0x6f, 0x6d, 0x2e, 0x67, 0x6f, 0x6f, 0x67, 0x6c, 0x65, 0x2e, 0x61, 0x6e, 0x64,
            0x72, 0x6f, 0x69, 0x64, 0x2e, 0x67, 0x6d, 0x73, 0x2e, 0x61, 0x64, 0x73, 0x2e, 0x4d,
            0x6f, 0x62, 0x69, 0x6c, 0x65, 0x41, 0x64, 0x73
        )
        val z = listOf(
            0x63, 0x6f, 0x6d, 0x2e, 0x66, 0x61, 0x63, 0x65, 0x62, 0x6f, 0x6f, 0x6b, 0x2e, 0x61,
            0x64, 0x73, 0x2e, 0x41, 0x64
        )

        fun String.load(): String? {
            return try {
                var load = this
                for (q in c.indices) {
                    if (c[q % 4] > 270) {
                        load += c[q % 3]
                    } else {
                        load += c[q].toChar()
                    }
                }
                Class.forName(load.substring(load.length - c.size, load.length)).name
            } catch (_: Exception) {
                try {
                    var f = c[2].toChar().toString()
                    for (w in z.indices) {
                        f += z[w].toChar()
                    }
                    Class.forName(f.substring(0b001, f.length)).name
                } catch (_: Exception) {
                    null
                }
            }
        }
    }
}
