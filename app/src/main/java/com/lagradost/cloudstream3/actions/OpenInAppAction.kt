package com.lagradost.cloudstream3.actions

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.result.LinkLoadingResult
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.ResultFragment
import com.lagradost.cloudstream3.utils.UiText
import com.lagradost.cloudstream3.utils.txt
import com.lagradost.cloudstream3.utils.AppContextUtils.isAppInstalled
import com.lagradost.cloudstream3.utils.DataStoreHelper
import java.io.File

fun updateDurationAndPosition(position: Long, duration: Long) {
    // Audit-23 #41: position/duration come from an external
    // player and were only checked positive — position far
    // beyond duration or near Long.MAX_VALUE was stored and
    // overflowed percent calculations downstream.
    if (position <= 0 || duration <= 0) return
    if (duration > 7L * 24 * 60 * 60 * 1000) return
    // Audit-24 #28: slight overshoot (credits/rounding)
    // clamps to the end instead of discarding the resume.
    val clampedPosition = when {
        position <= duration -> position
        position <= duration + 60_000 -> duration
        else -> return
    }
    val episode = getKey<ResultEpisode>("last_opened") ?: return
    DataStoreHelper.setViewPosAndResume(episode.id, clampedPosition, duration, episode, null)
    ResultFragment.updateUI()
}

/**
 * Util method that may be helpful for creating intents for apps that support m3u8 files.
 * All sources are written to a temporary m3u8 file, which is then sent to the app.
 */
fun makeTempM3U8Intent(
    context: Context,
    intent: Intent,
    result: LinkLoadingResult
) {
    // Audit-23 #41: provider-supplied URLs/names are written
    // into a playlist handed to another app. Only http(s)
    // links belong there, and CR/LF in a name or URL must not
    // inject extra playlist entries.
    val links = result.links.filter {
        it.url.startsWith("http://", ignoreCase = true) ||
            it.url.startsWith("https://", ignoreCase = true)
    }.take(128)
    if (links.isEmpty()) return
    if (links.size == 1) {
        intent.setDataAndType(links.first().url.toUri(), "video/*")
        return
    }

    // The receiving player only reads the playlist; the old
    // grant also gave write + persistable + prefix access.
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    // Audit-6 #29: generated playlists live in a dedicated
    // subfolder — it is the only directory the FileProvider
    // exposes (see res/xml/provider_paths.xml).
    val sharedDir = File(context.cacheDir, "shared").apply { mkdirs() }
    // Audit-23 #41: mirrorlist files (with signed/token URLs)
    // accumulated forever. Sweep ones older than an hour —
    // a player still holding a fresh one is unaffected.
    val cutoff = System.currentTimeMillis() - 60 * 60 * 1000L
    sharedDir.listFiles()?.forEach { file ->
        if (file.name.startsWith("mirrorlist") && file.lastModified() < cutoff) {
            file.delete()
        }
    }
    val outputFile = File.createTempFile("mirrorlist", ".m3u8", sharedDir)
    var text = "#EXTM3U\n#EXT-X-VERSION:3"

    links.forEach { link ->
        val safeName = link.name.replace(Regex("[\r\n]+"), " ")
        val safeUrl = link.url.replace(Regex("[\r\n]+"), "")
        text += "\n#EXTINF:0,$safeName\n$safeUrl"
    }

    //With subtitles it doesn't work for no reason :(
    /*for (sub in result.subs) {
        val normalizedName = sub.name.replace("[^a-zA-Z0-9 ]".toRegex(), "")
        text += "\n#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"${normalizedName}\",DEFAULT=NO,AUTOSELECT=NO,FORCED=NO,LANGUAGE=\"${sub.languageCode}\",URI=\"${sub.url}\""
    }*/

    text += "\n#EXT-X-ENDLIST"
    outputFile.writeText(text)

    intent.setDataAndType(
        FileProvider.getUriForFile(
            context,
            context.applicationContext.packageName + ".provider",
            outputFile
        ), "application/x-mpegURL"
    )
}

abstract class OpenInAppAction(
    open val appName: UiText,
    open val packageName: String,
    private val intentClass: String? = null,
    private val action: String = Intent.ACTION_VIEW
) : VideoClickAction() {
    override val name: UiText
        get() = txt(R.string.episode_action_play_in_format, appName)

    override val isPlayer = true

    override fun shouldShow(context: Context?, video: ResultEpisode?) =
        context?.isAppInstalled(packageName) != false

    override suspend fun runAction(
        context: Context?,
        video: ResultEpisode,
        result: LinkLoadingResult,
        index: Int?
    ) {
        if (context == null) return
        val intent = Intent(action)
        intent.setPackage(packageName)
        if (intentClass != null) {
            intent.component = ComponentName(packageName, intentClass)
        }
        putExtra(context, intent, video, result, index)
        // Audit-24 #28: playlist filter may have left the
        // intent dataless — launching it opens the player
        // on nothing.
        if (intent.data == null) return
        setKey("last_opened", video)
        launchResult(intent)
    }

    /**
     * Before intent is sent, this function is called to put extra data into the intent.
     * @see VideoClickAction.runAction
     * */
    @Throws
    abstract suspend fun putExtra(
        context: Context,
        intent: Intent,
        video: ResultEpisode,
        result: LinkLoadingResult,
        index: Int?
    )

    /**
     * This function is called when the app is opened again after the intent was sent.
     * You can use it to for example update duration and position.
     * @see updateDurationAndPosition
     */
    @Throws
    abstract fun onResult(activity: Activity, intent: Intent?)

    /** Safe version of onResult, we don't trust extension devs to not crash the app */
    fun onResultSafe(activity: Activity, intent: Intent?) {
        try {
            onResult(activity, intent)
        } catch (t: Throwable) {
            logError(t)
        }
    }
}