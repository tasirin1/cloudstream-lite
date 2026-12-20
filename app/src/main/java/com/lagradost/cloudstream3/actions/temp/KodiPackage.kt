package com.lagradost.cloudstream3.actions.temp

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import com.lagradost.cloudstream3.actions.OpenInAppAction
import com.lagradost.cloudstream3.ui.result.LinkLoadingResult
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.txt

/**
 * https://github.com/xbmc/xbmc/
 * https://github.com/xbmc/xbmc/blob/6a524b06c89168708a9486e01d0125b03737d1f6/tools/android/packaging/xbmc/src/Main.java.in#L64
 * https://github.com/xbmc/xbmc/blob/6a524b06c89168708a9486e01d0125b03737d1f6/xbmc/platform/android/activity/XBMCApp.cpp#L1382
 */
object KodiPackage : OpenInAppAction(
    appName = txt("Kodi"),
    packageName = "org.xbmc.kodi",
    intentClass = "org.xbmc.kodi.Splash"
) {
    override val oneSource: Boolean = true
    override suspend fun putExtra(
        context: Context,
        intent: Intent,
        video: ResultEpisode,
        result: LinkLoadingResult,
        index: Int?
    ) {
        val link = result.links.getOrNull(index ?: return) ?: return
        val headers = link.getAllHeaders()
        /** See https://kodi.wiki/view/HTTP */
        if (headers.isNotEmpty()) {
            // Audit-25 #42: pipe options are &-separated
            // key=value pairs, so a User-Agent with spaces or
            // a Referer with its own ?a=b&c=d query corrupted
            // every following header. Percent-encode both
            // sides (space as %20, not +, which Kodi would
            // pass through literally).
            intent.data = "${link.url}|${
                headers.map {
                    "${encodePipe(it.key)}=${encodePipe(it.value)}"
                }.joinToString(separator = "&")
            }".toUri()
        } else {
            intent.data = link.url.toUri()
        }
    }

    override fun onResult(activity: Activity, intent: Intent?) = Unit

    private fun encodePipe(value: String): String {
        val out = StringBuilder(value.length)
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt() and 0xFF
            val unreserved = c in 'A'.code..'Z'.code ||
                c in 'a'.code..'z'.code || c in '0'.code..'9'.code ||
                c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code
            if (unreserved) out.append(c.toChar())
            else out.append('%').append("%02X".format(c))
        }
        return out.toString()
    }
}