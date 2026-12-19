package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*

// Audit-3 #46: constant regexes hoisted out of function bodies;
// they were recompiled on every call.
private val hoistedRegex1 = Regex("""\s+|/\*.*?\*/""")
private val hoistedRegex2 = Regex("ext/javascript\">eval([\\s\\S]*?)</script>")
private val hoistedRegex3 = Regex("<title>(.*?)</title>", RegexOption.IGNORE_CASE)


open class Userload : ExtractorApi() {
    override var name = "Userload"
    override var mainUrl = "https://userload.co"
    override val requiresReferer = false

    private fun splitInput(input: String): List<String> {
        var counter = 0
        val array = mutableListOf<String>()
        var buffer = ""
        for (c in input) {
            when (c) {
                '(' -> counter++
                ')' -> counter--
                else -> {}
            }
            buffer += c
            if (counter == 0) {
                if (buffer.isNotBlank() && buffer != "+")
                    array.add(buffer)
                buffer = ""
            }
        }
        return array
    }

    private suspend fun evaluateMath(mathExpression: String): String {
        return jsValueToString(evalJs("eval($mathExpression)"))
    }

    private suspend fun decodeVideoJs(text: String): List<String> {
        // Audit-3 #20: the replace result used to be discarded, so
        // the cleanup never applied.
        val cleaned = text.replace(hoistedRegex1, "")
        val data = cleaned.split("""+(ﾟДﾟ)[ﾟoﾟ]""").getOrNull(1) ?: return emptyList()
        val chars = data.split("""+(ﾟДﾟ)[ﾟεﾟ]+""").drop(1)
        val newchars = chars.map { char ->
            char.replace("(oﾟｰﾟo)", "u")
                .replace("c", "0")
                .replace("(ﾟДﾟ)['0']", "c")
                .replace("ﾟΘﾟ", "1")
                .replace("!+[]", "1")
                .replace("-~", "1+")
                .replace("o", "3")
                .replace("_", "3")
                .replace("ﾟｰﾟ", "4")
                .replace("(+", "(")
        }

        val subchar = mutableListOf<String>()

        newchars.dropLast(1).forEach { v ->
            subchar.add(splitInput(v).map { evaluateMath(it).substringBefore(".") }.toString().filter { it.isDigit() })
        }
        var txtresult = ""
        subchar.forEach {
            // Audit-11 #14: the digit string is derived from
            // remote JS — a piece containing 8/9 (invalid
            // octal), an empty piece, or an over-long number
            // made toInt(8) throw NumberFormatException out of
            // getUrl. Skip unparseable pieces, like the rest of
            // this file's guards (Audit-3 #20).
            val code = it.toIntOrNull(8) ?: return@forEach
            txtresult = txtresult.plus(code.toChar())
        }
        val val1 = Regex(""""morocco="((.|\\n)*?)"&mycountry="""").find(txtresult)?.groups?.get(1)?.value?.drop(1)?.dropLast(1)
            ?: return emptyList()
        val val2 = txtresult.substringAfter("""&mycountry="+""").substringBefore(")")
        if (val1.isBlank() || val2.isBlank()) return emptyList()

        return listOf(val1, val2)
    }

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink>? {
        val extractedLinksList: MutableList<ExtractorLink> = mutableListOf()

        val response = app.get(url).text
        val jsToUnpack = hoistedRegex2.find(response)?.groups?.get(1)?.value
        // Audit-3 #20: forced indexes and !! on remote-controlled
        // content used to kill the whole extractor on any small
        // format change; bail out with null instead.
        val unpacked = JsUnpacker(jsToUnpack).unpack() ?: return null
        val videoJs = app.get("$mainUrl/api/assets/userload/js/videojs.js")
        val videoJsToDecode = videoJs.text
        val values = decodeVideoJs(videoJsToDecode)
        if (values.size < 2) return null
        val morocco = unpacked.split(";").firstOrNull { it.contains(values[0]) }
            ?.split("=")?.getOrNull(1)?.drop(1)?.dropLast(1) ?: return null
        val mycountry = unpacked.split(";").firstOrNull { it.contains(values[1]) }
            ?.split("=")?.getOrNull(1)?.drop(1)?.dropLast(1) ?: return null
        val videoLinkPage = app.post("$mainUrl/api/request/", data = mapOf(
            "morocco" to morocco,
            "mycountry" to mycountry
        ))
        val videoLink = videoLinkPage.text.trim()
        // Audit-23 #7: never publish a non-URL response body as
        // a link — it poisons downstream caches and mirrors.
        if (!videoLink.startsWith("http")) return null
        // Audit-3 #20: the title used to be fetched with a second
        // full GET of the same page; take it from the copy already
        // downloaded above.
        val nameSource = hoistedRegex3
            .find(response)?.groupValues?.get(1)?.trim() ?: name
        extractedLinksList.add(
            newExtractorLink(
                name,
                name,
                videoLink
            ) {
                this.referer = mainUrl
                this.quality = getQualityFromName(nameSource)
            }
        )

        return extractedLinksList
    }
}
