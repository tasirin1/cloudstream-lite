package com.lagradost.cloudstream3.utils

import android.content.Context
import com.lagradost.api.Log
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.basePathToFile
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects

object SubtitleUtils {

    // Only these files are allowed, so no videos as subtitles
    // Audit-30 B2: ".ssa" was missing although the
    // downloader saves SSA tracks with that extension —
    // they were never matched in the player or deleted.
    private val allowedExtensions = listOf(
        ".vtt", ".srt", ".txt", ".ass", ".ssa",
        ".ttml", ".sbv", ".dfxp"
    )

    private val EPISODE_MARKER_REGEX = Regex(
        "(?i)(?:^|[^a-z0-9])(?:s\\d{1,3}[ ._-]*e\\d{1,4}|e\\d{1,4}|" +
            "ep(?:isode)?[ ._-]*\\d{1,4}|season[ ._-]*\\d{1,3})" +
            "(?:$|[^a-z0-9])"
    )

    fun deleteMatchingSubtitles(context: Context, info: DownloadObjects.DownloadedFileInfo) {
        val cleanDisplay = cleanDisplayName(info.displayName)

        val base = basePathToFile(context, info.basePath)
        val folder =
            base?.gotoDirectory(info.relativePath, createMissingDirectories = false) ?: return
        val folderFiles = folder.listFiles() ?: return

        for (file in folderFiles) {
            val name = file.name() ?: continue
            if (!isMatchingSubtitle(name, info.displayName, cleanDisplay)) {
                continue
            }
            if (file.delete() != true) {
                Log.e("SubtitleDeletion", "Failed to delete subtitle file: $name")
            }
        }
    }

    /**
     * @param name the file name of the subtitle
     * @param display the file name of the video
     * @param cleanDisplay the cleanDisplayName of the video file name
     */
    fun isMatchingSubtitle(
        name: String,
        display: String,
        cleanDisplay: String
    ): Boolean {
        // Check if the file has a valid subtitle extension
        val hasValidExtension = allowedExtensions.any { name.endsWith(it, ignoreCase = true) }

        // We can't have the exact same file as a subtitle
        val isNotDisplayName = !name.equals(display, ignoreCase = true)

        // Check if the file name starts with a cleaned version of the display name.
        // Fork fix (audit #15): require a boundary after the prefix.
        // A bare startsWith matched "Show S1 E1" against the subtitle
        // of "Show S1 E10", deleting other episodes' subtitles.
        val cleanedName = cleanDisplayName(name)
        val startsWithCleanDisplay = cleanDisplay.isNotEmpty() &&
            cleanedName.startsWith(cleanDisplay, ignoreCase = true) &&
            (cleanedName.length == cleanDisplay.length ||
                !cleanedName[cleanDisplay.length].isLetterOrDigit())

        // Audit-30 A#1: the boundary check alone still let a
        // short display name claim other episodes' subtitles:
        // deleting "Show.mp4" (or "Show S1.mp4") matched
        // "Show S1 E2 English.srt" / "Show E2 English.srt"
        // because the remainder starts with a separator. The
        // remainder of a genuine subtitle is a language/forced
        // suffix (" English", ".en", " SDH"); if it carries an
        // episode/season marker of its own it belongs to a
        // different episode than the display name, whose own
        // marker (if any) is already inside cleanDisplay.
        val remainder = if (startsWithCleanDisplay) {
            cleanedName.substring(cleanDisplay.length)
        } else ""
        val remainderHasEpisodeMarker =
            EPISODE_MARKER_REGEX.containsMatchIn(remainder)

        return hasValidExtension && isNotDisplayName &&
            startsWithCleanDisplay && !remainderHasEpisodeMarker
    }

    fun cleanDisplayName(name: String): String {
        return name.substringBeforeLast('.').trim()
    }
}
