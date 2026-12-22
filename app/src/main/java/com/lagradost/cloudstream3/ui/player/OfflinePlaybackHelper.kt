package com.lagradost.cloudstream3.ui.player

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat.getString
import androidx.navigation.NavOptions
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.actions.temp.CloudStreamPackage
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.safefile.SafeFile

object OfflinePlaybackHelper {
    /**
     * Pop any existing player off the nav back stack before pushing the new one,
     * keeping the stack flat (at most one player at a time). This prevents an
     * OOM when many files are opened in sequence via DownloadedPlayerActivity.
     */
    private val replacePlayerNavOptions = NavOptions.Builder()
        .setPopUpTo(R.id.navigation_player, inclusive = true, saveState = false)
        .build()

    fun playLink(activity: Activity, url: String) {
        activity.navigate(
            R.id.global_to_navigation_player, GeneratorPlayer.newInstance(
                LinkGenerator(
                    listOf(
                        BasicLink(url)
                    ), id = url.hashCode()
                ), 0
            ),
            replacePlayerNavOptions
        )
    }

    // Audit-30 A#2: DownloadedPlayerActivity is exported, so
    // these extras are attacker-controlled. They were parsed
    // and handed to the player verbatim: a MinimalVideoLink
    // uri of file:///… (or a subtitle url of file:///…)
    // made the player read arbitrary local files the app can
    // reach, header values could carry CRLF, and unbounded
    // arrays/strings/positions went straight into state.
    // Validate at this boundary: http/https (with a host, no
    // embedded credentials) or content:// only, bounded
    // counts/sizes, sanitised headers and names.
    private fun isPlayableExternalUrl(url: String?): Boolean {
        if (url.isNullOrBlank() || url.length > 8192) return false
        val uri = runCatching { Uri.parse(url.trim()) }.getOrNull()
            ?: return false
        return when (uri.scheme?.lowercase()) {
            "http", "https" ->
                !uri.host.isNullOrBlank() && uri.userInfo == null
            "content" -> true
            else -> false
        }
    }

    private fun sanitisedHeaders(
        headers: Map<String, String>,
    ): Map<String, String> = headers.entries.asSequence()
        .take(32)
        .filter { (key, value) ->
            key.length in 1..128 && value.length <= 8192 &&
                key.none { it <= ' ' || it == ':' } &&
                value.none { it == '\r' || it == '\n' }
        }
        .associate { it.key to it.value }

    private fun sanitisedLink(
        link: CloudStreamPackage.MinimalVideoLink,
    ): CloudStreamPackage.MinimalVideoLink? {
        val urlOk = isPlayableExternalUrl(link.url)
        val uriOk = link.uri?.let {
            isPlayableExternalUrl(it.toString())
        } == true
        if (!urlOk && !uriOk) return null
        return link.copy(
            url = if (urlOk) link.url?.trim() else null,
            uri = if (uriOk) link.uri else null,
            name = link.name?.take(200),
            headers = sanitisedHeaders(link.headers),
            quality = link.quality?.coerceIn(0, 4320),
        )
    }

    private fun sanitisedSubtitle(
        sub: CloudStreamPackage.MinimalSubtitleLink,
    ): CloudStreamPackage.MinimalSubtitleLink? {
        if (!isPlayableExternalUrl(sub.url)) return null
        val mime = sub.mimeType.lowercase()
            .substringBefore(';').trim()
        return sub.copy(
            url = sub.url.trim(),
            mimeType = if (mime in SUBTITLE_MIME_TYPES) mime
            else "text/vtt",
            name = sub.name?.take(200),
            headers = sanitisedHeaders(sub.headers),
        )
    }

    private val SUBTITLE_MIME_TYPES = setOf(
        "text/vtt", "application/x-subrip", "text/x-ssa",
        "application/ttml+xml", "application/pgs",
        "application/dvbsubs", "application/mp4vtt",
        "application/tx3g", "application/octet-stream",
    )

    // See CloudStreamPackage
    fun playIntent(activity: Activity, intent: Intent?): Boolean {
        if (intent == null) return false
        val links = intent.getStringArrayExtra(CloudStreamPackage.LINKS_EXTRA)
            ?.asSequence()?.take(64)
            ?.filter { it.length <= 32_768 }
            ?.mapNotNull {
                tryParseJson<CloudStreamPackage.MinimalVideoLink>(it)
            }
            ?.mapNotNull { sanitisedLink(it) }
            ?.toList() ?: emptyList()
        if (links.isEmpty()) return false
        val subs = intent.getStringArrayExtra(CloudStreamPackage.SUBTITLE_EXTRA)
            ?.asSequence()?.take(64)
            ?.filter { it.length <= 32_768 }
            ?.mapNotNull {
                tryParseJson<CloudStreamPackage.MinimalSubtitleLink>(it)
            }
            ?.mapNotNull { sanitisedSubtitle(it) }
            ?.toList() ?: emptyList()

        val id = intent.getIntExtra(CloudStreamPackage.ID_EXTRA, -1)
        val pos = intent.getLongExtra(CloudStreamPackage.POSITION_EXTRA, -1L)
        val dur = intent.getLongExtra(CloudStreamPackage.DURATION_EXTRA, -1L)

        // A week is beyond any real media; anything past it
        // (or past the declared duration) is a poisoned
        // resume slot, not a position.
        val maxPositionMs = 7L * 24 * 60 * 60 * 1000
        val positionOk = pos in 0..maxPositionMs &&
            (dur <= 0 || (dur <= maxPositionMs && pos <= dur))
        if (id != -1 && positionOk) {
            val duration = if (dur in pos..maxPositionMs) {
                dur
            } else DataStoreHelper.getViewPos(id)?.duration
                ?.takeIf { it in pos..maxPositionMs } ?: pos
            // Audit-20 #5: the write was unconditional, so a
            // re-delivered intent (process death + task
            // restore) rewound the position to the intent's
            // stale value, discarding progress saved while
            // watching. Never move the stored position
            // backwards for the same id.
            val stored = DataStoreHelper.getViewPos(id)
            if (stored == null || pos >= stored.position) {
                DataStoreHelper.setViewPos(id, pos, duration)
            }
        }

        activity.navigate(
            R.id.global_to_navigation_player, GeneratorPlayer.newInstance(
                MinimalLinkGenerator(
                    links,
                    subs,
                    if (id != -1) id else null,
                ), 0
            ),
            replacePlayerNavOptions
        )
        return true
    }

    fun playUri(activity: Activity, uri: Uri) {
        if (uri.scheme == "magnet") {
            playLink(activity, uri.toString())
            return
        }
        val name = SafeFile.fromUri(activity, uri)?.name()
        activity.navigate(
            R.id.global_to_navigation_player, GeneratorPlayer.newInstance(
                DownloadFileGenerator(
                    listOf(
                        ExtractorUri(
                            uri = uri,
                            name = name ?: getString(activity, R.string.downloaded_file),
                            // well not the same as a normal id, but we take it as users may want to
                            // play downloaded files and save the location
                            // Audit-13 #19: hash the FULL uri — the
                            // file name alone made every same-named
                            // file in different folders share one
                            // resume-position slot (watch 40 min of
                            // /Movies/movie.mp4 and /Download/movie.mp4
                            // resumed at minute 40 too).
                            id = uri.toString().hashCode()
                        )
                    )
                ), 0
            ),
            replacePlayerNavOptions
        )
    }
}