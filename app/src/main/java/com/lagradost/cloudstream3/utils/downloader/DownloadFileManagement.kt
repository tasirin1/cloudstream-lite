package com.lagradost.cloudstream3.utils.downloader

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.getFolderPrefix
import com.lagradost.cloudstream3.isEpisodeBased
import com.lagradost.safefile.MediaFileContentType
import com.lagradost.safefile.SafeFile

object DownloadFileManagement {
    private const val RESERVED_CHARS = "|\\?*<\":>+[]/\'"
    internal fun sanitizeFilename(name: String, removeSpaces: Boolean = false): String {
        var tempName = name
        for (c in RESERVED_CHARS) {
            tempName = tempName.replace(c, ' ')
        }
        if (removeSpaces) tempName = tempName.replace(" ", "")
        // Fork fix (audit #21): dots survived sanitizing, so a provider
        // supplied name of ".." (or a leading-dot name) could escape or
        // shadow entries in the download folder. Strip edge dots and
        // never return an empty name.
        // Audit-23 #56: cap the name well under the 255-byte
        // filesystem limit — extension, subtitle language and
        // the movie parent-id suffix are appended later, and
        // an overlong provider title failed creation outright.
        // Audit-24 #25: 160 chars can be 480 UTF-8 bytes (CJK)
        // — cap by bytes per code point, never splitting a
        // surrogate pair.
        // Audit-29 B#7: control chars (newline/NUL/tab from a
        // provider title) survived into the filename and failed
        // creation on SAF providers; take(160) could also split
        // a surrogate pair, leaving a lone surrogate the byte
        // cap below happily appended.
        val noControl = tempName.map { if (it.isISOControl()) ' ' else it }
            .joinToString("")
        var capped = noControl.replace("  ", " ").trim(' ', '.').take(160)
        if (capped.isNotEmpty() && capped.last().isHighSurrogate()) {
            capped = capped.dropLast(1)
        }
        val sb = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < capped.length) {
            val cp = capped.codePointAt(i)
            val n = when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            if (bytes + n > 200) break
            sb.appendCodePoint(cp)
            bytes += n
            i += Character.charCount(cp)
        }
        return sb.toString().trim(' ', '.').ifEmpty { "file" }
    }

    /**
     * Used for getting video player subs.
     * @return List of pairs for the files in this format: <Name, Uri>
     * */
    internal fun getFolder(
        context: Context,
        relativePath: String,
        basePath: String?
    ): List<Pair<String, Uri>>? {
        val base = basePathToFile(context, basePath)
        val folder =
            base?.gotoDirectory(relativePath, createMissingDirectories = false) ?: return null


        return folder.listFiles()
            ?.mapNotNull { (it.name() ?: "") to (it.uri() ?: return@mapNotNull null) }
    }

    /**
     * Turns a string to an UniFile. Used for stored string paths such as settings.
     * Should only be used to get a download path.
     * */
    internal fun basePathToFile(context: Context, path: String?): SafeFile? {
        return when {
            path.isNullOrBlank() -> getDefaultDir(context)
            path.startsWith("content://") -> SafeFile.fromUri(context, path.toUri())
            else -> SafeFile.fromFilePath(context, path)
        }
    }

    /**
     * Base path where downloaded things should be stored, changes depending on settings.
     * Returns the file and a string to be stored for future file retrieval.
     * UniFile.filePath is not sufficient for storage.
     * */
    internal fun Context.getBasePath(): Pair<SafeFile?, String?> {
        val settingsManager = PreferenceManager.getDefaultSharedPreferences(this)
        val basePathSetting = settingsManager.getString(getString(R.string.download_path_key), null)
        return basePathToFile(this, basePathSetting) to basePathSetting
    }

    internal fun getFileName(
        context: Context,
        metadata: DownloadObjects.DownloadEpisodeMetadata
    ): String {
        val base = getFileName(context, metadata.name, metadata.episode, metadata.season)
        // Audit-23 #31: movies share one folder per type and
        // the file name was the bare title, so two same-title
        // movies (remake, another provider) overwrote each
        // other — including delete/resume hitting the wrong
        // file. The parent id is stable per title instance,
        // so every recompute of the name agrees. Existing
        // downloads keep working through their stored
        // DownloadedFileInfo path; only a re-download lands
        // under the new name.
        // Audit-29 B#27: episode==null with a season (specials)
        // also had no disambiguating suffix, so same-name
        // specials overwrote each other in the show folder.
        return if (metadata.episode == null) {
            "$base [${metadata.parentId}]"
        } else {
            base
        }
    }

    internal fun getFileName(
        context: Context,
        epName: String?,
        episode: Int?,
        season: Int?
    ): String {
        // kinda ugly ik
        return sanitizeFilename(
            if (epName == null) {
                // Audit-29 B#27: null episode interpolated as the
                // literal text "null" in the file name.
                when {
                    season != null && episode != null ->
                        "${context.getString(R.string.season)} $season ${context.getString(R.string.episode)} $episode"
                    season != null ->
                        "${context.getString(R.string.season)} $season"
                    episode != null ->
                        "${context.getString(R.string.episode)} $episode"
                    else -> "file"
                }
            } else {
                if (episode != null) {
                    if (season != null) {
                        "${context.getString(R.string.season)} $season ${context.getString(R.string.episode)} $episode - $epName"
                    } else {
                        "${context.getString(R.string.episode)} $episode - $epName"
                    }
                } else {
                    epName
                }
            }
        )
    }


    internal fun DownloadObjects.DownloadedFileInfo.toFile(context: Context): SafeFile? {
        return basePathToFile(context, this.basePath)?.gotoDirectory(
            relativePath,
            createMissingDirectories = false
        )
            ?.findFile(displayName)
    }

    // Audit-28 #2: the episode folder was the sanitized title.
    // A provider renaming the series (or the same title from
    // another provider) split one series over two folders or
    // merged two series into one, and a recomputed folder no
    // longer matched where earlier episodes/subtitles live.
    // Key the folder by the stable parent id instead; existing
    // downloads keep working through their stored
    // DownloadedFileInfo.relativePath, only new episodes land
    // under the id folder.
    internal fun getFolder(currentType: TvType, stableId: Int): String {
        return if (currentType.isEpisodeBased()) {
            "${currentType.getFolderPrefix()}/$stableId"
        } else currentType.getFolderPrefix()
    }

    /**
     * Gets the default download path as an UniFile.
     * Vital for legacy downloads, be careful about changing anything here.
     *
     * As of writing UniFile is used for everything but download directory on scoped storage.
     * Special ContentResolver fuckery is needed for that as UniFile doesn't work.
     * */
    fun getDefaultDir(context: Context): SafeFile? {
        // See https://www.py4u.net/discuss/614761
        return SafeFile.fromMedia(
            context, MediaFileContentType.Downloads
        )
    }

}