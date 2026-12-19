package com.lagradost.cloudstream3.extractors

import com.fleeksoft.ksoup.Ksoup
import com.lagradost.cloudstream3.APIHolder.unixTimeMS
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getPostForm
import com.lagradost.cloudstream3.extractors.helper.isPublicHttpUrl
import com.lagradost.cloudstream3.utils.newExtractorLink

// Audit-3 #46: constant regexes hoisted out of function bodies;
// they were recompiled on every call.
// Audit-23 #10: bounded negated classes — the lazy-group
// version backtracked cubically on a crafted onclick value.
private val hoistedRegex1 =
    Regex("download_video\\('([^']{0,512})','([^']{0,512})','([^']{0,512})'\\)")


//class SBPlay1 : SBPlay() {
//    override var mainUrl = "https://sbplay1.com"
//}

//class SBPlay2 : SBPlay() {
//    override var mainUrl = "https://sbplay2.com"
//}

open class SBPlay : ExtractorApi() {
    override var mainUrl = "https://sbplay.one"
    override var name = "SBPlay"
    override val requiresReferer = false

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink> {
        val response = app.get(url, referer = referer).text
        val document = Ksoup.parse(response)

        val links = ArrayList<ExtractorLink>()

        // Audit-23 #47: cap rows — each costs a GET, a POST,
        // and possibly a multi-second form delay.
        val tree = document.select("table > tbody > tr > td > a")
            .filter { hoistedRegex1.matchEntire(it.attr("onclick")) != null }.take(32)
        for (item in tree) {
            val onDownload = item.attr("onclick")
            val name = "${this.name} - ${item.text()}"
            try {
                hoistedRegex1.matchEntire(onDownload)?.let {
                    val id = it.groupValues[1]
                    val mode = it.groupValues[2]
                    val hash = it.groupValues[3]
                    val href = "https://sbplay.one/dl?op=download_orig&id=$id&mode=$mode&hash=$hash"
                    val hrefResponse = app.get(href).text
                    app.post(
                        "https://sbplay.one/?op=notifications&open=&_=$unixTimeMS",
                        referer = href
                    )
                    val hrefDocument = Ksoup.parse(hrefResponse)
                    val hrefSpan = hrefDocument.selectFirst("span > a")
                    if (hrefSpan == null) {
                        getPostForm(href, hrefResponse)?.let { form ->
                            val postDocument = Ksoup.parse(form)
                            val downloadBtn =
                                postDocument.selectFirst("a.downloadbtn")?.attr("href")
                            if (downloadBtn.isNullOrEmpty()) {
                                val hrefSpan2 = postDocument.selectFirst("span > a")?.attr("href")
                                if (hrefSpan2 != null && isPublicHttpUrl(hrefSpan2)) {
                                    links.add(
                                        newExtractorLink(
                                            this.name,
                                            name,
                                            hrefSpan2
                                        )
                                    )
                                } else {
                                    // no link found!!!
                                }
                            } else if (isPublicHttpUrl(downloadBtn)) {
                                links.add(
                                    newExtractorLink(
                                        this.name,
                                        name,
                                        downloadBtn
                                    )
                                )
                            }
                        }
                    } else {
                        val link = hrefSpan.attr("href")
                        if (isPublicHttpUrl(link)) links.add(
                            newExtractorLink(
                                this.name,
                                name,
                                link
                            )
                        )
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                logError(e)
            }
        }

        return links
    }
}