package com.lagradost.cloudstream3.utils

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.WorkerThread
import androidx.core.net.toUri
import androidx.fragment.app.FragmentActivity
import androidx.preference.PreferenceManager
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getActivity
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.plugins.PLUGIN_FILE_HASHES_KEY
import com.lagradost.cloudstream3.plugins.PLUGINS_KEY
import com.lagradost.cloudstream3.plugins.PLUGINS_KEY_LOCAL
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.ui.settings.SettingsFragmentScreen.launchSafe
import com.lagradost.cloudstream3.ui.settings.extensions.REPOSITORIES_KEY
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.DataStore.getDefaultSharedPrefs
import com.lagradost.cloudstream3.utils.DataStore.getSharedPrefs
import com.lagradost.cloudstream3.utils.UIHelper.checkWrite
import com.lagradost.cloudstream3.utils.UIHelper.requestRW
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.setupStream
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager.QUEUE_KEY
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.KEY_DOWNLOAD_INFO
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.KEY_RESUME_IN_QUEUE
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.KEY_RESUME_PACKAGES
import com.lagradost.safefile.MediaFileContentType
import com.lagradost.safefile.SafeFile
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.internal.closeQuietly
import java.io.IOException
import java.io.OutputStream
import java.io.PrintWriter
import java.lang.System.currentTimeMillis
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object BackupUtils {

    // Audit-6 #23: generous ceiling for a settings backup file;
    // anything larger is not a backup this app wrote.
    private const val MAX_RESTORE_FILE_BYTES = 50_000_000L
    // Audit-26 #58: key/value caps (a 50 MB file of tiny keys
    // could otherwise plant ~millions of prefs entries).
    // Audit-27: caps must not reject legitimate backups.
    // A large library/watch-state JSON value legitimately
    // exceeds 5M chars and download-header keys can exceed
    // 512 chars; the 50 MB file ceiling already bounds the
    // total, so per-value/per-key caps only need to stop
    // pathological shapes, not real data.
    private const val MAX_RESTORE_KEYS = 200_000
    private const val MAX_RESTORE_KEY_CHARS = 2_048
    private const val MAX_RESTORE_VALUE_CHARS = 45_000_000

    /**
     * No sensitive or breaking data in the backup
     */
    private val nonTransferableKeys = listOf(

        // The plugins themselves are not backed up
        PLUGINS_KEY,
        PLUGINS_KEY_LOCAL,
        // Audit-16 #15: the load-time integrity anchors are
        // device-local state like the plugins themselves —
        // a restored anchor map made loadPlugin reject
        // legitimately updated plugin files until they were
        // re-downloaded.
        PLUGIN_FILE_HASHES_KEY,
        // Audit-23 #12: the local-plugin opt-in is a security
        // gate (Audit-3 #13) — a shared backup must not be
        // able to open it.
        "local_plugins_enabled",
        // Audit-25 #41: visual identity keys — a shared backup
        // must not silently re-theme/re-language the app (the
        // theme picker is gone, so a restored theme would also
        // freeze; see Audit-25 #8).
        "app_theme_key",
        "primary_color_key",
        "app_locale",

        AccountManager.ACCOUNT_TOKEN,
        AccountManager.ACCOUNT_IDS,
        // Audit-15 #14: provider usernames are account data
        // too — the names store sat next to its two blocked
        // siblings but was itself transferable, so shared
        // backups carried every provider account's name.
        AccountManager.ACCOUNT_ID_NAMES,

        // Audit-10 #6: the accounts array (DataStoreHelper's
        // "data_store_helper/account") embeds every profile's
        // lockPin. Restoring someone else's backup could plant
        // unknown PINs on all profiles — or strip the owner's
        // PINs on a shared device. Same reasoning as
        // biometric_key below.
        "data_store_helper/account",

        // TODO proper getter for string res keys to ensure that they are updated
        "biometric_key", // can lock down users if backup is shared on a incompatible device
        "nginx_user", // Nginx user key

        // No access rights after restore data from backup
        "download_path_key",
        "download_path_key_visual",
        "backup_path_key",
        "backup_dir_path_key",

        // When sharing backup we do not want to transfer what is essentially the password
        // Note that this is deprecated, and can be removed after all tokens have expired
        "anilist_token",
        "anilist_user",
        "mal_user",
        "mal_token",
        "mal_refresh_token",
        "mal_unixtime",
        "open_subtitles_user",
        "subdl_user",
        "simkl_token",


        // Downloads can not be restored from backups.
        // The download path URI can not be transferred.
        // In the future we may potentially write metadata to files in the download directory
        // and make it possible to restore download folders using that metadata.
        DOWNLOAD_EPISODE_CACHE_BACKUP,
        DOWNLOAD_EPISODE_CACHE,

        // Download headers are unintuitively used in the resume watching system.
        // We can therefore not prune download headers in backups.
        // DOWNLOAD_HEADER_CACHE_BACKUP,
        // DOWNLOAD_HEADER_CACHE,


        // This may overwrite valid local data with invalid data
        KEY_DOWNLOAD_INFO,

        // Prevent backups from automatically starting downloads
        KEY_RESUME_IN_QUEUE,
        KEY_RESUME_PACKAGES,
        QUEUE_KEY,

        // Prevent automatic plugin download after restoring backup
        // Audit-25 #10: a shared/hostile backup could inject
        // plugin repositories (and fake "prebuilt" ones, which
        // the UI treats as trusted/undeletable) and get code
        // downloaded from attacker servers. Repositories are
        // added explicitly by the user, never via backup.
        REPOSITORIES_KEY,
        "PREBUILT_REPOSITORIES",
    )

    /** false if key should not be contained in backup */
    private fun String.isTransferable(): Boolean {
        // Audit-3 #36: substring matching used to exclude legitimate
        // keys that merely contain a blacklisted name (e.g. a key
        // containing "mal_token" inside a longer name). Match the
        // key itself, or the key as a folder prefix ("folder/path").
        return !nonTransferableKeys.any { this == it || this.startsWith("$it/") }
    }

    private var restoreFileSelector: ActivityResultLauncher<Array<String>>? = null

    // Kinda hack, but I couldn't think of a better way
    @Serializable
    data class BackupVars(
        @JsonProperty("_Bool") @SerialName("_Bool") val bool: Map<String, Boolean>?,
        @JsonProperty("_Int") @SerialName("_Int") val int: Map<String, Int>?,
        @JsonProperty("_String") @SerialName("_String") val string: Map<String, String>?,
        @JsonProperty("_Float") @SerialName("_Float") val float: Map<String, Float>?,
        @JsonProperty("_Long") @SerialName("_Long") val long: Map<String, Long>?,
        @JsonProperty("_StringSet") @SerialName("_StringSet") val stringSet: Map<String, Set<String>?>?,
    )

    @Serializable
    data class BackupFile(
        @JsonProperty("datastore") @SerialName("datastore") val datastore: BackupVars,
        @JsonProperty("settings") @SerialName("settings") val settings: BackupVars,
    )

    @Suppress("UNCHECKED_CAST")
    private fun getBackup(context: Context): BackupFile {
        val allData = context.getSharedPrefs().all.filter { it.key.isTransferable() }
        val allSettings = context.getDefaultSharedPrefs().all.filter { it.key.isTransferable() }

        val allDataSorted = BackupVars(
            allData.filter { it.value is Boolean } as? Map<String, Boolean>,
            allData.filter { it.value is Int } as? Map<String, Int>,
            allData.filter { it.value is String } as? Map<String, String>,
            allData.filter { it.value is Float } as? Map<String, Float>,
            allData.filter { it.value is Long } as? Map<String, Long>,
            allData.filter { it.value as? Set<String> != null } as? Map<String, Set<String>>,
        )

        val allSettingsSorted = BackupVars(
            allSettings.filter { it.value is Boolean } as? Map<String, Boolean>,
            allSettings.filter { it.value is Int } as? Map<String, Int>,
            allSettings.filter { it.value is String } as? Map<String, String>,
            allSettings.filter { it.value is Float } as? Map<String, Float>,
            allSettings.filter { it.value is Long } as? Map<String, Long>,
            allSettings.filter { it.value as? Set<String> != null } as? Map<String, Set<String>>,
        )

        return BackupFile(
            allDataSorted,
            allSettingsSorted,
        )
    }

    @WorkerThread
    fun restore(
        context: Context?,
        backupFile: BackupFile,
        restoreSettings: Boolean,
        restoreDataStore: Boolean,
    ) {
        if (context == null) return
        // Audit-26 #15: validate the whole file BEFORE writing
        // anything. Jackson coercion + per-type maps let one
        // key appear under several types (last write won
        // silently), null string-sets and non-finite floats
        // through; a hostile/corrupt backup half-applied.
        validateBackupVars(backupFile.settings)
        validateBackupVars(backupFile.datastore)
        // Audit-26 #58: one editor + commit per prefs file —
        // twelve separate apply() calls could half-apply on
        // process death and reported success regardless.
        // Audit-27: two prefs files cannot commit atomically
        // together; snapshot both first and roll back on any
        // failure so a restore never half-applies (settings
        // new, datastore old) while reporting an error.
        val settingsSnapshot = if (restoreSettings) {
            HashMap(context.getDefaultSharedPrefs().all)
        } else null
        val dataSnapshot = if (restoreDataStore) {
            HashMap(context.getSharedPrefs().all)
        } else null
        try {
            if (restoreSettings) {
                context.restoreVars(backupFile.settings, true)
            }
            if (restoreDataStore) {
                context.restoreVars(backupFile.datastore)
            }
        } catch (t: Throwable) {
            settingsSnapshot?.let {
                restoreSnapshot(context, it, true)
            }
            dataSnapshot?.let {
                restoreSnapshot(context, it, false)
            }
            throw t
        }

        // Audit-3 #9: the restores above wrote through a raw Editor,
        // bypassing PreferenceDelegate caches; invalidate them so the
        // restored accounts/settings apply without a force-stop.
        PreferenceDelegate.invalidateAllDelegateCaches()

        // Audit-14 #8: the account_key_index key is
        // transferable (Audit-10 #6 blocks "account" exactly /
        // "account/" prefix, and this key starts "account_"),
        // so a restore can switch the active profile — but
        // AccountManager's in-memory account caches were never
        // refreshed on this path (only setAccount does it), so
        // auth kept using the OLD profile's logins while local
        // data read the new profile's folder until a
        // force-stop. Refresh them like setAccount does.
        AccountManager.updateAccountIds()
        AccountManager.updateCachedAccounts()

        // Make sure the library is fresh
        for (api in AccountManager.syncApis) {
            api.requireLibraryRefresh = true
        }
    }

    private fun validateBackupVars(vars: BackupVars) {
        val seen = HashSet<String>()
        fun checkKeys(map: Map<String, *>? ) {
            map?.keys?.forEach { key ->
                require(key.isNotBlank()) { "Blank backup key" }
                require(key.length <= MAX_RESTORE_KEY_CHARS) { "Backup key too long" }
                require(seen.add(key)) { "Duplicate backup key with conflicting types: $key" }
            }
        }
        checkKeys(vars.bool); checkKeys(vars.int); checkKeys(vars.string)
        checkKeys(vars.float); checkKeys(vars.long); checkKeys(vars.stringSet)
        vars.float?.values?.forEach {
            require(it.isFinite()) { "Non-finite float in backup" }
        }
        vars.stringSet?.forEach { (key, value) ->
            require(value != null) { "Null string set in backup: $key" }
            value?.forEach {
                require(it.length <= MAX_RESTORE_VALUE_CHARS) { "Backup value too long" }
            }
        }
        vars.string?.values?.forEach {
            require(it.length <= MAX_RESTORE_VALUE_CHARS) { "Backup value too long" }
        }
        // Audit-27: custom sites in a foreign backup become
        // provider clones pointed at the backup author's
        // URLs. Validate every entry's URL (and bound the
        // list) before anything is written.
        vars.string?.get(USER_PROVIDER_API)?.let { raw ->
            val sites = runCatching {
                parseJson<Array<com.lagradost.cloudstream3.ui.settings.SettingsGeneral.CustomSite>>(raw)
            }.getOrNull()
            require(sites != null) { "Invalid custom sites in backup" }
            require(sites.size <= 100) { "Too many custom sites in backup" }
            sites.forEach { site ->
                require(
                    com.lagradost.cloudstream3.ui.settings.SettingsGeneral
                        .isValidCustomSiteUrl(site.url)
                ) { "Invalid custom site URL in backup" }
                require(site.name.length <= 100 && site.lang.length <= 16) {
                    "Invalid custom site in backup"
                }
            }
        }
        require(seen.size <= MAX_RESTORE_KEYS) { "Too many backup keys" }
    }

    fun backup(context: Context?) = ioSafe {
        if (context == null) return@ioSafe
        runBackup(context)
    }


    // Audit-5 #28: backups are serialized. The filename has
    // one-second resolution (Audit-4 #40) and setupStream deletes
    // an existing file of the same name, so two backups starting
    // in the same second targeted the same file: interleaved
    // writes, and a
    // "success" report for a file the other run then replaced.
    private val backupMutex = Mutex()

    private suspend fun runBackup(context: Context): Boolean =
        backupMutex.withLock { runBackupLocked(context) }

    private suspend fun runBackupLocked(context: Context): Boolean {
        var fileStream: OutputStream? = null
        var printStream: PrintWriter? = null
        // Audit-6 #25: tracked so a failed write can remove the
        // partial file (see the catch block).
        var streamData: DownloadObjects.StreamData? = null

        try {
            if (!context.checkWrite()) {
                showToast(R.string.backup_failed, Toast.LENGTH_LONG)
                context.getActivity()?.requestRW()
                return false
            }

            // Audit-4 #40: seconds added — minute resolution made
            // two backups within the same minute (e.g. a manual
            // backup right after the scheduled one) collide on
            // the same filename and silently overwrite each other.
            val date = SimpleDateFormat("yyyy_MM_dd_HH_mm_ss", Locale.getDefault()).format(
                Date(currentTimeMillis())
            )
            val displayName = "CS3_Backup_${date}"
            val backupFile = getBackup(context)
            val stream = setupBackupStream(context, displayName)
            streamData = stream

            fileStream = stream.openNew()
            printStream = PrintWriter(fileStream)
            printStream.print(backupFile.toJson())
            // Audit-3 #5: PrintWriter swallows IOExceptions (they
            // only surface via checkError()), so a failed write
            // (full storage, revoked SAF permission) still showed
            // the success toast over an empty/corrupt file.
            if (printStream.checkError()) {
                throw IOException("Backup write failed")
            }
            showToast(R.string.backup_success, Toast.LENGTH_LONG)
            return true
        } catch (e: Exception) {
            // Audit-6 #25: a write that failed midway left the
            // partial file under the proper backup name, where it
            // looked like a valid backup (and a later restore
            // picking the newest file would fail parsing it while
            // the user believed the backup existed). Remove it.
            //
            // Audit-7 #22: close the streams FIRST. The delete
            // used to run while the PrintWriter was still open
            // (it is closed in the finally below) — on SAF /
            // MediaStore targets deleting an open file can fail
            // silently, and the close afterwards flushed the
            // writer's remaining buffer into the file that was
            // supposed to be gone.
            printStream?.closeQuietly()
            fileStream?.closeQuietly()
            try {
                streamData?.delete()
            } catch (_: Exception) {
                // Best effort; the failure toast below still runs.
            }
            logError(e)
            try {
                showToast(
                    txt(R.string.backup_failed_error_format, e.toString()),
                    Toast.LENGTH_LONG,
                )
            } catch (e: Exception) {
                logError(e)
            }
            return false
        } finally {
            printStream?.closeQuietly()
            fileStream?.closeQuietly()
        }
    }

    @Throws(IOException::class)
    private fun setupBackupStream(
        context: Context,
        name: String,
        ext: String = "txt"
    ): DownloadObjects.StreamData {
        return setupStream(
            baseFile = getCurrentBackupDir(context).first ?: getDefaultBackupDir(context)
            ?: throw IOException("Bad config"),
            name,
            folder = null,
            extension = ext,
            tryResume = false,
        )
    }

    fun FragmentActivity.setUpBackup() {
        try {
            restoreFileSelector =
                registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
                    if (uri == null) return@registerForActivityResult
                    val activity = this
                    ioSafe {
                        try {
                            val input = activity.contentResolver.openInputStream(uri)
                                ?: return@ioSafe

                            // Audit-3 #33: the stream was never
                            // closed; read it inside use {}.
                            // Audit-6 #23: readText() had no size
                            // bound — picking a huge file (e.g. a
                            // video) as the "backup" OOM-crashed
                            // the STB instead of failing cleanly.
                            val text = input.use { stream ->
                                val out = java.io.ByteArrayOutputStream()
                                val buffer = ByteArray(16 * 1024)
                                var total = 0L
                                while (true) {
                                    val read = stream.read(buffer)
                                    if (read < 0) break
                                    total += read
                                    if (total > MAX_RESTORE_FILE_BYTES) {
                                        throw IOException(
                                            "Backup file exceeds $MAX_RESTORE_FILE_BYTES bytes"
                                        )
                                    }
                                    out.write(buffer, 0, read)
                                }
                                out.toString(Charsets.UTF_8.name())
                            }
                            val restoredValue = parseJson<BackupFile>(text)

                            restore(
                                activity,
                                restoredValue,
                                restoreSettings = true,
                                restoreDataStore = true,
                            )
                            activity.runOnUiThread { activity.recreate() }
                        } catch (e: Exception) {
                            logError(e)
                            main { // smth can fail in .format
                                showToast(
                                    getString(R.string.restore_failed_format).format(e.toString())
                                )
                            }
                        }
                    }
                }
        } catch (e: Exception) {
            logError(e)
        }
    }

    fun Activity.restorePrompt() {
        runOnUiThread {
            restoreFileSelector?.launchSafe(
                arrayOf(
                    "text/plain",
                    "text/str",
                    "text/x-unknown",
                    "application/json",
                    "unknown/unknown",
                    "content/unknown",
                    "application/octet-stream",
                )
            )
        }
    }

    private fun restoreSnapshot(
        context: Context,
        snapshot: Map<String, *>,
        isSettings: Boolean
    ) {
        runCatching {
            val prefs = if (isSettings) {
                context.getDefaultSharedPrefs()
            } else {
                context.getSharedPrefs()
            }
            val editor = prefs.edit().clear()
            snapshot.forEach { (key, value) ->
                when (value) {
                    is Boolean -> editor.putBoolean(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                    is String -> editor.putString(key, value)
                    is Set<*> -> editor.putStringSet(
                        key,
                        value.filterIsInstance<String>().toSet()
                    )
                }
            }
            editor.commit()
        }
    }

    private fun Context.restoreVars(
        vars: BackupVars,
        isEditingAppSettings: Boolean = false,
    ) {
        val editor = DataStore.editor(this, isEditingAppSettings)
        fun <T> putAll(map: Map<String, T>?) {
            map?.forEach {
                if (it.key.isTransferable()) {
                    editor.setKeyRaw(it.key, it.value)
                }
            }
        }
        putAll(vars.bool); putAll(vars.int); putAll(vars.string)
        putAll(vars.float); putAll(vars.long); putAll(vars.stringSet)
        check(editor.commit()) { "Backup restore commit failed" }
    }

    /**
     * Copy of [com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getDefaultDir],
     * modified for backup-specific paths.
     */
    fun getDefaultBackupDir(context: Context): SafeFile? {
        return SafeFile.fromMedia(context, MediaFileContentType.Downloads)
    }

    /**
     * Copy of [com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getBasePath],
     * modified for backup-specific paths.
     */
    fun getCurrentBackupDir(context: Context): Pair<SafeFile?, String?> {
        val settingsManager = PreferenceManager.getDefaultSharedPreferences(context)
        val basePathSetting =
            settingsManager.getString(context.getString(R.string.backup_path_key), null)
        return baseBackupPathToFile(context, basePathSetting) to basePathSetting
    }

    /**
     * Copy of [com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.basePathToFile],
     * modified for backup-specific paths.
     */
    private fun baseBackupPathToFile(context: Context, path: String?): SafeFile? {
        return when {
            path.isNullOrBlank() -> getDefaultBackupDir(context)
            path.startsWith("content://") -> SafeFile.fromUri(context, path.toUri())
            else -> SafeFile.fromFilePath(context, path)
        }
    }
}
