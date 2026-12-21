package com.lagradost.cloudstream3.plugins

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.content.res.Resources
import android.os.Build
import android.os.Environment
import android.util.Log
import android.widget.Toast
import androidx.annotation.WorkerThread
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.fragment.app.FragmentActivity
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.APIHolder.removePluginMapping
import com.lagradost.cloudstream3.AllLanguagesName
import com.lagradost.cloudstream3.AutoDownloadMode
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKeyRaw
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.InternalAPI
import com.lagradost.cloudstream3.MainAPI.Companion.settingsForProvider
import com.lagradost.cloudstream3.MainActivity.Companion.afterPluginsLoadedEvent
import com.lagradost.cloudstream3.MainActivity.Companion.lastError
import com.lagradost.cloudstream3.PROVIDER_STATUS_DOWN
import com.lagradost.cloudstream3.PROVIDER_STATUS_OK
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.actions.VideoClickActionHolder
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.amapLimited
import com.lagradost.cloudstream3.mvvm.debugPrint
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.plugins.RepositoryManager.PREBUILT_REPOSITORIES
import com.lagradost.cloudstream3.plugins.RepositoryManager.downloadPluginToFile
import com.lagradost.cloudstream3.plugins.RepositoryManager.getRepoPlugins
import com.lagradost.cloudstream3.plugins.RepositoryManager.sha256
import com.lagradost.cloudstream3.ui.settings.extensions.REPOSITORIES_KEY
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import com.lagradost.cloudstream3.utils.AppContextUtils.getApiProviderLangSettings
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.UIHelper.colorFromAttribute
import com.lagradost.cloudstream3.utils.UiText
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.sanitizeFilename
import com.lagradost.cloudstream3.utils.extractorApis
import com.lagradost.cloudstream3.utils.txt
import dalvik.system.PathClassLoader
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File
import java.lang.ref.WeakReference
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import com.lagradost.cloudstream3.plugins.RepositoryManager.ONLINE_PLUGINS_FOLDER

// Different keys for local and not since local can be removed at any time without app knowing, hence the local are getting rebuilt on every app start
/** Read at most [limit] bytes (InputStream.readNBytes is API 33+). */
private fun InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (out.size() < limit) {
        val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (read < 0) break
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

const val PLUGINS_KEY = "PLUGINS_KEY"
const val PLUGINS_KEY_LOCAL = "PLUGINS_KEY_LOCAL"
const val PLUGIN_FILE_HASHES_KEY = "PLUGIN_FILE_HASHES_KEY"

const val EXTENSIONS_CHANNEL_ID = "cloudstream3.extensions"
const val EXTENSIONS_CHANNEL_NAME = "Extensions"
const val EXTENSIONS_CHANNEL_DESCRIPT = "Extension notification channel"

// Data class for internal storage
@Serializable
data class PluginData(
    @JsonProperty("internalName") @SerialName("internalName") val internalName: String,
    @JsonProperty("url") @SerialName("url") val url: String?,
    @JsonProperty("isOnline") @SerialName("isOnline") val isOnline: Boolean,
    @JsonProperty("filePath") @SerialName("filePath") val filePath: String,
    @JsonProperty("version") @SerialName("version") val version: Int,
) {
    @WorkerThread
    fun toSitePlugin(): SitePlugin {
        return SitePlugin(
            this.filePath,
            PROVIDER_STATUS_OK,
            maxOf(1, version),
            1,
            internalName,
            internalName,
            emptyList(),
            File(this.filePath).name,
            null,
            null,
            null,
            null,
            File(this.filePath).length(),
            // No file hash for local plugins. Local plugins have no use for the hash, and it's expensive to compute.
            null
        )
    }
}

// This is used as a placeholder / not set version
const val PLUGIN_VERSION_NOT_SET = Int.MIN_VALUE

// This always updates
const val PLUGIN_VERSION_ALWAYS_UPDATE = -1

object PluginManager {
    // Prevent multiple writes at once
    val lock = Mutex()

    // Audit-26 #13: per-file operation locks. Update-all, a
    // manual install and a delete of the SAME plugin file used
    // to race on the shared .new/.bak siblings and anchor,
    // corrupting the swap. Striped mutexes bound memory; a
    // hash collision only serializes two unrelated plugins.
    private val pluginFileLocks = Array(64) { Mutex() }

    // Audit-27: reentrancy + timeout for the striped locks.
    // Plugin load() is arbitrary code running under the file
    // lock (see loadPlugin); if it calls back into a plugin
    // operation, a plain Mutex deadlocks forever. Track held
    // stripes in the coroutine context: re-entering for a
    // DIFFERENT file on a colliding stripe proceeds (the
    // collision only ever meant extra serialization), while
    // re-entering for the SAME file is a recursive operation
    // on a half-loaded plugin and fails fast instead of
    // hanging. Acquisition also times out so a wedged holder
    // cannot queue delete/update/load forever.
    private class PluginFileLockElement(
        val held: Map<Int, String>
    ) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        companion object Key :
            kotlin.coroutines.CoroutineContext.Key<PluginFileLockElement>
    }

    suspend fun <T> withPluginFileLock(filePath: String, block: suspend () -> T): T {
        val stripe =
            (filePath.hashCode() and Int.MAX_VALUE) % pluginFileLocks.size
        val held = kotlin.coroutines.coroutineContext[PluginFileLockElement]
            ?.held ?: emptyMap()
        held[stripe]?.let { heldPath ->
            if (heldPath == filePath) {
                throw IllegalStateException(
                    "Recursive plugin operation on $filePath"
                )
            }
            // Stripe collision with another file: already
            // serialized by the outer holder, run reentrantly.
            return block()
        }
        val mutex = pluginFileLocks[stripe]
        val acquired = kotlinx.coroutines.withTimeoutOrNull(120_000) {
            mutex.lock()
            true
        } ?: throw IllegalStateException("Plugin busy: $filePath")
        try {
            return kotlinx.coroutines.withContext(
                PluginFileLockElement(held + (stripe to filePath))
            ) { block() }
        } finally {
            if (acquired) mutex.unlock()
        }
    }

    // Audit-11 #6: absolute paths of ".new" staging files a
    // plugin download is currently writing. The startup sweep
    // and deletePlugin (Audit-10 #10) must not delete a
    // staging file out from under an in-flight transfer —
    // a concurrent plugin load could
    // otherwise kill a user-started update mid-download.
    private val inFlightStagingFiles =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    // Audit-27: in-flight plugin download jobs by file path.
    // Removing a repository used to delete its folder/records
    // while a download for it kept running; the download then
    // finished, recreated the file and re-registered the
    // plugin — a ghost of a deleted repository. removeRepository
    // cancels and joins these first.
    private val inFlightDownloads =
        java.util.concurrent.ConcurrentHashMap<String, MutableSet<kotlinx.coroutines.Job>>()

    suspend fun <T> trackPluginDownload(
        filePath: String,
        block: suspend () -> T
    ): T {
        val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
            ?: return block()
        val jobs = inFlightDownloads.getOrPut(filePath) {
            java.util.Collections.synchronizedSet(mutableSetOf())
        }
        jobs.add(job)
        try {
            return block()
        } finally {
            jobs.remove(job)
            if (jobs.isEmpty()) inFlightDownloads.remove(filePath, jobs)
        }
    }

    suspend fun cancelDownloadsUnder(folderPath: String) {
        val prefix = folderPath + File.separator
        val jobs = inFlightDownloads.entries
            .filter { it.key.startsWith(prefix) }
            .flatMap { synchronized(it.value) { it.value.toList() } }
        if (jobs.isEmpty()) return
        Log.i(TAG, "Cancelling ${jobs.size} download(s) under $folderPath")
        jobs.forEach { it.cancel() }
        // Bounded join: a wedged transfer must not hang repo
        // removal forever; the delete below still runs.
        kotlinx.coroutines.withTimeoutOrNull(15_000) {
            jobs.forEach { it.join() }
        }
    }

    const val TAG = "PluginManager"

    private var hasCreatedNotChanel = false

    /**
     * Store data about the plugin for fetching later
     * */
    private suspend fun setPluginData(data: PluginData) {
        lock.withLock {
            // Slim #11: every load re-persisted the whole
            // plugin list (JSON serialize + prefs write,
            // O(n^2) over a bulk load) even when the stored
            // record was already identical. Skip the write
            // when exactly one identical record is stored;
            // this also keeps list order stable across loads.
            if (data.isOnline) {
                val plugins = getPluginsOnline()
                val existing = plugins.filter { it.filePath == data.filePath }
                if (existing.size == 1 && existing.first() == data) {
                    return@withLock
                }
                val newPlugins = plugins.filter { it.filePath != data.filePath } + data
                setKey(PLUGINS_KEY, newPlugins)
            } else {
                val plugins = getPluginsLocal()
                val existing = plugins.filter { it.filePath == data.filePath }
                if (existing.size == 1 && existing.first() == data) {
                    return@withLock
                }
                setKey(PLUGINS_KEY_LOCAL, plugins.filter { it.filePath != data.filePath } + data)
            }
        }
    }

    private suspend fun deletePluginData(data: PluginData?) {
        if (data == null) return
        lock.withLock {
            if (data.isOnline) {
                // Audit-5 #32: this filtered by url, so deleting
                // one plugin also unregistered its twin — the
                // same plugin file published by another
                // repository (same URL, different filePath).
                // setPluginData and the local branch both key by
                // filePath; do the same here.
                val all = getPluginsOnline()
                val plugins = all.filter { it.filePath != data.filePath }
                // Slim #11: no rewrite when nothing was removed.
                if (plugins.size != all.size) setKey(PLUGINS_KEY, plugins)
            } else {
                val all = getPluginsLocal()
                val plugins = all.filter { it.filePath != data.filePath }
                if (plugins.size != all.size) {
                    setKey(PLUGINS_KEY_LOCAL, plugins)
                }
            }
        }
    }

    suspend fun deleteRepositoryData(repositoryPath: String) {
        lock.withLock {
            // Audit-7 #24: match on a path boundary, not a raw
            // substring — contains() also matched a DIFFERENT
            // repository whose folder path merely contains this
            // one (e.g. ".../repo" matching ".../repo2/..."), so
            // deleting one repo unregistered the other's plugins.
            val belongsToRepo = { path: String ->
                path == repositoryPath ||
                    path.startsWith(repositoryPath + File.separator)
            }
            // Audit-7 #6: the removed plugins' anchors go with
            // them (see deletePlugin).
            val removed = getPluginsOnline().filter {
                belongsToRepo(it.filePath)
            }
            val plugins = getPluginsOnline().filter {
                !belongsToRepo(it.filePath)
            }
            val file = File(repositoryPath)
            safe {
                if (file.exists()) file.deleteRecursively()
            }
            // Slim #11: no rewrite when nothing was removed.
            if (removed.isNotEmpty()) setKey(PLUGINS_KEY, plugins)
            removed.forEach { removePluginHash(it.filePath) }
        }
    }

    /**
     * Deletes all generated oat files which will force Android to recompile the dex extensions.
     * This might fix unrecoverable SIGSEGV exceptions when old oat files are loaded in a new app update.
     */
    fun deleteAllOatFiles(context: Context) {
        File("${context.filesDir}/${ONLINE_PLUGINS_FOLDER}").listFiles()?.forEach { repo ->
            repo.listFiles { file -> file.name == "oat" && file.isDirectory }?.forEach { file ->
                val success = file.deleteRecursively()
                Log.i(TAG, "Deleted oat directory: ${file.absolutePath} Success=$success")
            }
        }
    }


    // Fork fix (audit #9): load-time integrity anchor. Downloads are
    // hash-verified; remember the verified hash per file path and
    // re-check it on every load, so a plugin file swapped on disk
    // afterwards is refused instead of silently executed. Local
    // sideloaded plugins have no anchor by design.
    // Audit-3 #15: the anchor map used to be read + parsed from
    // SharedPreferences on every single plugin load and rewritten on
    // every store, making startup and mass downloads O(n^2) in the
    // number of plugins. It is now cached in memory; this object is
    // the only writer.
    @Volatile
    private var pluginHashCache: Map<String, String>? = null

    // Audit-6 #27: set when the stored anchor map exists but
    // cannot be parsed. pluginHashMap() then falls back to an
    // empty map — indistinguishable from "no anchors stored" —
    // which used to disable the load-time integrity check for
    // EVERY online plugin with only a log line. loadPlugin
    // refuses online plugins while this is set (fail-closed,
    // like the digest policy in Audit-4 #5): an unreadable
    // anchor store means nothing can be verified.
    @Volatile
    private var pluginHashStoreCorrupt = false

    // Audit-18 #1: read the anchor map from the RAW stored
    // string. The old code caught around getKey(), but getKey
    // swallows parse failures itself and returns null — the
    // catch never fired, a corrupt map read as an empty one,
    // and the Audit-6 #27 fail-closed flag could never be
    // set. Returns null ONLY for "stored but unparseable".
    private fun readStoredHashMap(): Map<String, String>? {
        val raw = getKeyRaw(PLUGIN_FILE_HASHES_KEY) ?: return emptyMap()
        return try {
            parseJson<Map<String, String>>(raw) ?: emptyMap()
        } catch (e: Exception) {
            logError(e)
            null
        }
    }

    private fun pluginHashMap(): Map<String, String> {
        pluginHashCache?.let { return it }
        // Audit-4 #4: initialize under the same lock storePluginHash
        // uses. The unsynchronized lazy init could finish after a
        // store had already written a newer cache, rolling the
        // in-memory map back to a stale snapshot.
        return synchronized(pluginHashLock) {
            pluginHashCache ?: run {
                // Audit sesi 15 #11: a parse failure used to be swallowed and
                // treated as "no anchor", silently disabling the integrity
                // check for every online plugin. At least leave evidence.
                val hashes = readStoredHashMap() ?: run {
                    pluginHashStoreCorrupt = true
                    emptyMap()
                }
                pluginHashCache = hashes
                hashes
            }
        }
    }

    private fun getStoredPluginHash(filePath: String): String? {
        // Stored value: "sha256-<hex>". Values written before
        // Audit-4 #48 may carry a "|<length>|<lastModified>"
        // suffix (the removed unchanged-file stamp); the
        // substringBefore keeps those readable.
        return pluginHashMap()[filePath]?.substringBefore('|')
    }

    // Serializes the read-modify-write in storePluginHash: parallel
    // downloads (amap) used to race and silently drop anchors
    // (audit sesi 15 #10).
    private val pluginHashLock = Any()

    fun storePluginHash(filePath: String, hash: String) {
        synchronized(pluginHashLock) {
            // Audit-4 #48: the bare hash is stored; the
            // "|length|mtime" stamp Audit-3 #15 appended is gone
            // with the load-time shortcut that consumed it.
            val stamped = hash
            // Audit-4 #4: build on a fresh read of the stored map,
            // not on the read cache. A cache initialized from a
            // failed read (empty map) would otherwise be written
            // back over the real anchors on the next store, wiping
            // every other plugin's anchor. As before Audit-3 #15,
            // a read that throws aborts the store instead.
            // Audit-18 #1: abort on an unparseable store
            // (the old getKey-based guard could never fire —
            // see readStoredHashMap) instead of overwriting
            // every other plugin's anchor with a partial map.
            val current = readStoredHashMap() ?: return
            // Slim #11: storing the anchor that is already
            // stored rewrote the whole map; skip the write.
            if (current[filePath] == stamped) {
                pluginHashCache = current
                pluginHashStoreCorrupt = false
                return
            }
            val updated = current + (filePath to stamped)
            pluginHashCache = updated
            setKey(PLUGIN_FILE_HASHES_KEY, updated)
            // Audit-7 #26: this store just read the stored map
            // successfully and wrote a fresh one back, so the
            // store is demonstrably healthy again — clear the
            // Audit-6 #27 corruption flag. It used to stick for
            // the process lifetime, refusing every anchorless
            // online plugin until an app restart even after the
            // transient read failure was long gone.
            pluginHashStoreCorrupt = false
        }
    }

    // Audit-6 #9: read/remove counterparts of storePluginHash,
    // used by the Compose update path to roll a failed update
    // back to the previously installed file and its anchor.
    fun storedPluginHash(filePath: String): String? {
        return getStoredPluginHash(filePath)
    }

    fun removePluginHash(filePath: String) {
        synchronized(pluginHashLock) {
            // Audit-18 #1: same live guard as storePluginHash.
            val current = readStoredHashMap() ?: return
            // Slim #11: removing an absent anchor rewrote
            // the whole map; skip the write.
            if (filePath !in current) {
                pluginHashCache = current
                pluginHashStoreCorrupt = false
                return
            }
            val updated = current - filePath
            pluginHashCache = updated
            setKey(PLUGIN_FILE_HASHES_KEY, updated)
            // Audit-7 #26: same recovery as storePluginHash.
            pluginHashStoreCorrupt = false
        }
    }

    // Slim #11: the stored plugin lists were JSON-parsed
    // from SharedPreferences on EVERY call (bulk load,
    // update check, extensions screen, ...). Cache the
    // parsed array keyed by the raw stored string: the
    // raw value is re-read each call (in-memory prefs
    // lookup, usually the identical String instance), so
    // any writer — including one bypassing this object —
    // is seen immediately and a stale list can never be
    // served. Callers must not mutate the returned array
    // (none do; they filter/map/concatenate).
    @Volatile
    private var pluginsOnlineCache: Pair<String?, Array<PluginData>>? = null

    @Volatile
    private var pluginsLocalCache: Pair<String?, Array<PluginData>>? = null

    private fun getPluginsCached(
        key: String,
        cache: Pair<String?, Array<PluginData>>?,
        store: (Pair<String?, Array<PluginData>>) -> Unit
    ): Array<PluginData> {
        val raw = getKeyRaw(key)
        cache?.let {
            if (it.first === raw || it.first == raw) return it.second
        }
        val parsed = if (raw == null) {
            emptyArray()
        } else {
            try {
                parseJson<Array<PluginData>>(raw) ?: emptyArray()
            } catch (e: Exception) {
                // Same verdict as getKey: unparseable reads
                // as empty, with a trace in the log.
                logError(e)
                emptyArray()
            }
        }
        store(raw to parsed)
        return parsed
    }

    fun getPluginsOnline(): Array<PluginData> =
        getPluginsCached(PLUGINS_KEY, pluginsOnlineCache) {
            pluginsOnlineCache = it
        }

    fun getPluginsLocal(): Array<PluginData> =
        getPluginsCached(PLUGINS_KEY_LOCAL, pluginsLocalCache) {
            pluginsLocalCache = it
        }

    private val CLOUD_STREAM_FOLDER =
        Environment.getExternalStorageDirectory().absolutePath + "/Cloudstream3/"

    private val LOCAL_PLUGINS_PATH = CLOUD_STREAM_FOLDER + "plugins"

    // Audit-26 #70: parallel loads overwrote/cleared one
    // shared slot, so crash reports named the wrong (or no)
    // plugin. Track the set; the public value joins it.
    private val currentlyLoadingSet =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    val currentlyLoading: String?
        get() = currentlyLoadingSet.takeIf { it.isNotEmpty() }
            ?.joinToString(",")

    // Maps filepath to plugin
    // Audit-15 #15: paths with a load currently in flight.
    // The duplicate guard below used to check-then-instantiate
    // non-atomically, so two concurrent loads of one file both
    // ran the plugin constructor; the claim makes the check
    // and the reservation one step (guarded by the plugins
    // lock, released in loadPlugin's finally).
    private val loadingPluginPaths: MutableSet<String> = mutableSetOf()

    // Slim #11: global cap of 4 concurrent plugin loads
    // (hash + dex + load()). Each bulk path already staged
    // itself at 4, but the deferred load ran online (4)
    // and local (4) in parallel — 8 dex loads at once on
    // a weak STB — and download/update paths could stack
    // on top. The permit is taken in loadPluginLocked, so
    // every path shares the cap. A load triggered from
    // inside another plugin's load() bypasses the permit
    // (marker in the coroutine context): it is already
    // serialized by its parent, and queueing it could
    // deadlock four parents waiting on their children.
    private val pluginLoadSemaphore = Semaphore(4)

    private class PluginLoadPermitElement :
        kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        companion object Key :
            kotlin.coroutines.CoroutineContext.Key<PluginLoadPermitElement>
    }

    // Audit-27: unload requested while a load of the same path
    // is still in flight (hot reload / repo removal racing a
    // deferred load). unloadPlugin found nothing registered
    // and returned, then the load registered a ghost plugin
    // nobody wanted. The load consumes the tombstone after
    // load() and unloads itself instead of persisting.
    private val unloadRequestedPaths =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    val plugins: MutableMap<String, BasePlugin> =
        LinkedHashMap<String, BasePlugin>()

    // Maps urls to plugin
    val urlPlugins: MutableMap<String, BasePlugin> =
        LinkedHashMap<String, BasePlugin>()

    // filePath -> url key, guarded by synchronized(urlPlugins)
    private val pluginUrls: MutableMap<String, String> = HashMap()

    // Fork fix (audit #6): the maps are plain LinkedHashMaps whose
    // writes are guarded by synchronized(map) blocks. Route ALL reads
    // through the same lock; iterating or reading the raw maps from
    // other threads while a load writes can corrupt them.
    fun getPluginByPath(filePath: String): BasePlugin? =
        synchronized(plugins) { plugins[filePath] }

    fun getPluginByUrl(url: String): BasePlugin? =
        synchronized(urlPlugins) { urlPlugins[url] }

    fun hasPluginUrl(url: String): Boolean =
        synchronized(urlPlugins) { urlPlugins.containsKey(url) }

    private val classLoaders: MutableMap<PathClassLoader, BasePlugin> =
        HashMap<PathClassLoader, BasePlugin>()

    var loadedLocalPlugins = false
        private set

    var loadedOnlinePlugins = false
        private set

    // Perf2 #1: bulk plugin load is deferred until first use
    // (search/provider picker/any screen beyond home, queued
    // downloads, or a home provider that is not the single
    // startup-loaded one). Startup only loads the home plugin
    // and runs the update check. The activity is held weakly
    // and re-registered on every MainActivity create, so a
    // destroyed activity is never retained or used.
    @Volatile
    private var deferredActivityRef: WeakReference<Activity>? = null

    @Volatile
    var deferredPluginsLoaded = false
        private set

    // Serializes the deferred bulk load against the download
    // phase of the startup update check, so a plugin file is
    // never swapped (.bak/.new) while the bulk load reads it.
    // The update metadata fetch stays outside the lock.
    private val bulkPluginLoadMutex = Mutex()

    // Perf2 #1: plugins the update check found disabled. The
    // bulk load may run after that check, so it must skip them
    // instead of resurrecting a provider marked down.
    @Volatile
    private var disabledOnlinePluginPaths: Set<String> = emptySet()

    @Suppress("FunctionName")
    @InternalAPI
    fun ___DO_NOT_CALL_FROM_A_PLUGIN_registerDeferredPluginLoad(activity: Activity) {
        if (!deferredPluginsLoaded) {
            deferredActivityRef = WeakReference(activity)
        }
    }

    /** Fire-and-forget first-use trigger; idempotent. */
    @Suppress("FunctionName")
    @InternalAPI
    fun ___DO_NOT_CALL_FROM_A_PLUGIN_requestDeferredPluginsLoaded() {
        if (!deferredPluginsLoaded) {
            ioSafe { ___DO_NOT_CALL_FROM_A_PLUGIN_ensureDeferredPluginsLoaded() }
        }
    }

    /**
     * Loads every online + local plugin exactly once, however
     * many first-use triggers race. Returns false when there is
     * nothing to load with yet (safe mode, or no activity has
     * registered, e.g. a sticky download-service restart), so a
     * later trigger can retry.
     */
    @Suppress("FunctionName")
    @InternalAPI
    @Throws
    suspend fun ___DO_NOT_CALL_FROM_A_PLUGIN_ensureDeferredPluginsLoaded(
        fallbackContext: Context? = null
    ): Boolean {
        if (deferredPluginsLoaded) return true
        assertNonRecursiveCallstack()
        if (isSafeMode()) return false
        return bulkPluginLoadMutex.withLock {
            if (deferredPluginsLoaded) return@withLock true
            // Audit-26 #3: a sticky download-service restart has
            // no activity; plugin loading only needs a Context,
            // so fall back to the caller's application context
            // instead of returning false and stranding downloads.
            val activity: Context = deferredActivityRef?.get()
                ?: fallbackContext?.applicationContext
                ?: return@withLock false
            Log.i(TAG, "Loading deferred plugins on first use")
            coroutineScope {
                val online = async {
                    try {
                        ___DO_NOT_CALL_FROM_A_PLUGIN_loadAllOnlinePlugins(activity)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logError(e)
                    }
                    loadedOnlinePlugins = true
                    afterPluginsLoadedEvent.invoke(false)
                }
                val local = async {
                    // The local opt-in toggle may have loaded them
                    // already; loading again would wipe
                    // PLUGINS_KEY_LOCAL and then duplicate-skip
                    // every file, losing the local plugin list.
                    if (!loadedLocalPlugins) {
                        try {
                            ___DO_NOT_CALL_FROM_A_PLUGIN_loadAllLocalPlugins(
                                activity,
                                false
                            )
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logError(e)
                            loadedLocalPlugins = true
                        }
                    }
                }
                online.await()
                local.await()
            }
            deferredPluginsLoaded = true
            deferredActivityRef = null
            afterPluginsLoadedEvent.invoke(false)
            true
        }
    }

    private fun filesContentEqual(a: File, b: File): Boolean {
        if (a.length() != b.length()) return false
        a.inputStream().buffered(64 * 1024).use { inputA ->
            b.inputStream().buffered(64 * 1024).use { inputB ->
                val bufA = ByteArray(64 * 1024)
                val bufB = ByteArray(64 * 1024)
                while (true) {
                    val readA = inputA.read(bufA)
                    if (readA < 0) return inputB.read() < 0
                    var offset = 0
                    while (offset < readA) {
                        val readB = inputB.read(bufB, offset, readA - offset)
                        if (readB < 0) return false
                        offset += readB
                    }
                    if (!bufA.contentEquals(bufB)) {
                        // contentEquals compares whole buffers;
                        // tail beyond readA may differ stale data.
                        for (i in 0 until readA) {
                            if (bufA[i] != bufB[i]) return false
                        }
                    }
                }
            }
        }
    }

    private suspend fun maybeLoadPlugin(context: Context, file: File): Boolean {
        val name = file.name
        // Audit-25 #41: .CS3/.ZIP from a file manager were
        // silently skipped.
        return if (file.extension.equals("zip", ignoreCase = true) ||
            file.extension.equals("cs3", ignoreCase = true)
        ) {
            loadPlugin(
                context,
                file,
                PluginData(name, null, false, file.absolutePath, PLUGIN_VERSION_NOT_SET)
            )
        } else {
            Log.i(TAG, "Skipping invalid plugin file: $file")
            false
        }
    }


    // Helper class for updateAllOnlinePluginsAndLoadThem
    data class OnlinePluginData(
        val savedData: PluginData,
        val onlineData: PluginWrapper,
    ) {
        val isOutdated =
            onlineData.plugin.version > savedData.version || onlineData.plugin.version == PLUGIN_VERSION_ALWAYS_UPDATE
        val isDisabled = onlineData.plugin.status == PROVIDER_STATUS_DOWN

        fun validOnlineData(context: Context): Boolean {
            return getPluginPath(
                context,
                savedData.internalName,
                onlineData.repositoryData.url
            ).absolutePath == savedData.filePath
        }
    }


    suspend fun loadSinglePlugin(context: Context, apiName: String): Boolean {
        return (getPluginsOnline().firstOrNull {
            // Most of the time the provider ends with Provider which isn't part of the api name
            it.internalName.replace("provider", "", ignoreCase = true) == apiName
        }
            ?: getPluginsLocal().firstOrNull {
                it.internalName.replace("provider", "", ignoreCase = true) == apiName
            })?.let { savedData ->
            // OnlinePluginData(savedData, onlineData)
            loadPlugin(
                context,
                File(savedData.filePath),
                savedData
            )
        } ?: false
    }

    /**
     * Needs to be run before other plugin loading because plugin loading can not be overwritten
     * 1. Gets all online data about the downloaded plugins
     * 2. If disabled do nothing
     * 3. If outdated download and load the plugin
     * 4. Else load the plugin normally
     *
     * DO NOT USE THIS IN A PLUGIN! It may case an infinite recursive loop lagging or crashing everyone's devices.
     * If you use it from a plugin, do not expect a stable jvmName, SO DO NOT USE IT!
     */
    @Suppress("FunctionName")
    @InternalAPI
    @Throws
    suspend fun ___DO_NOT_CALL_FROM_A_PLUGIN_updateAllOnlinePluginsAndLoadThem(
        activity: Activity,
        loadAllFirst: Boolean = true
    ) {
        assertNonRecursiveCallstack()
        // Audit-24 #30: safe mode gated only local plugins;
        // online plugins (the usual crash-loop culprit) still
        // loaded and updated.
        if (isSafeMode()) {
            Log.w(TAG, "Skipping online plugins: safe mode")
            loadedOnlinePlugins = true
            return
        }


        // Perf2 #1: at startup (loadAllFirst = false) only the
        // update check runs; outdated plugins are downloaded
        // and loaded below, the rest stay deferred until first
        // use. Other callers keep the load-everything behavior.
        if (loadAllFirst) {
            ___DO_NOT_CALL_FROM_A_PLUGIN_loadAllOnlinePlugins(activity)
            afterPluginsLoadedEvent.invoke(false)
        }

        val urls = (getKey<Array<RepositoryData>>(REPOSITORIES_KEY)
            ?: emptyArray()) + PREBUILT_REPOSITORIES

        val onlinePlugins = urls.toList().amap {
            getRepoPlugins(it) ?: emptyList()
        }.flatten().distinctBy { it.repositoryData.url to it.plugin.url }

        // Iterates over all offline plugins, compares to remote repo and returns the plugins which are outdated
        val outdatedPlugins = getPluginsOnline().map { savedData ->
            onlinePlugins
                .filter { onlineData -> savedData.internalName == onlineData.plugin.internalName }
                .map { onlineData ->
                    OnlinePluginData(savedData, onlineData)
                }.filter {
                    it.validOnlineData(activity)
                }
        }.flatten().distinctBy { it.onlineData.repositoryData.url to it.onlineData.plugin.url }

        debugPrint {
            "Outdated plugins: ${outdatedPlugins.filter { it.isOutdated }}"
        }

        disabledOnlinePluginPaths = outdatedPlugins
            .filter { it.isDisabled }
            .map { it.savedData.filePath }
            .toSet()

        // Audit-14 #33: filled from parallel amap children —
        // a plain ArrayList loses/corrupts entries under
        // concurrent add().
        val updatedPlugins =
            java.util.Collections.synchronizedList(mutableListOf<String>())

        // Perf2 #1: file swaps/downloads serialize against a
        // concurrently triggered deferred bulk load.
        bulkPluginLoadMutex.withLock {
        outdatedPlugins.amapLimited(4) { pluginData -> // Audit-26 #61: download+dex load bound
            if (pluginData.isDisabled) {
                //updatedPlugins.add(activity.getString(R.string.single_plugin_disabled, pluginData.onlineData.second.name))
                unloadPlugin(pluginData.savedData.filePath)
            } else if (pluginData.isOutdated) {
                downloadPlugin(
                    activity,
                    pluginData.onlineData.plugin.url,
                    pluginData.onlineData.plugin.fileHash,
                    pluginData.savedData.internalName,
                    File(pluginData.savedData.filePath),
                    true
                ).let { success ->
                    if (success)
                        updatedPlugins.add(pluginData.onlineData.plugin.name)
                }
            }
        }
        }

        main {
            val uitext = txt(R.string.plugins_updated, updatedPlugins.size)
            createNotification(activity, uitext, updatedPlugins)
            /*val navBadge = (activity as MainActivity).binding?.navRailView?.getOrCreateBadge(R.id.navigation_settings)
            navBadge?.isVisible = true
            navBadge?.number = 5*/
        }

        // ioSafe {
        // Perf2 #1: with the bulk load deferred, online plugins
        // are not all loaded yet; ensureDeferredPluginsLoaded
        // owns this flag in that mode.
        if (loadAllFirst) {
            loadedOnlinePlugins = true
        }
        afterPluginsLoadedEvent.invoke(false)
        // }

        Log.i(TAG, "Plugin update done!")
    }

    /**
     * Automatically download plugins not yet existing on local
     * 1. Gets all online data from online plugins repo
     * 2. Fetch all not downloaded plugins
     * 3. Download them and reload plugins
     *
     * DO NOT USE THIS IN A PLUGIN! It may case an infinite recursive loop lagging or crashing everyone's devices.
     * If you use it from a plugin, do not expect a stable jvmName, SO DO NOT USE IT!
     */
    @Suppress("FunctionName")
    @InternalAPI
    @Throws
    suspend fun ___DO_NOT_CALL_FROM_A_PLUGIN_downloadNotExistingPluginsAndLoad(
        activity: Activity,
        mode: AutoDownloadMode
    ) {
        assertNonRecursiveCallstack()
        if (isSafeMode()) {
            Log.w(TAG, "Skipping plugin download: safe mode")
            loadedOnlinePlugins = true
            return
        }

        // Audit-14 #33: see above.
        val newDownloadPlugins =
            java.util.Collections.synchronizedList(mutableListOf<String>())
        val urls = (getKey<Array<RepositoryData>>(REPOSITORIES_KEY)
            ?: emptyArray()) + PREBUILT_REPOSITORIES
        val onlinePlugins = urls.toList().amap {
            getRepoPlugins(it)?.toList() ?: emptyList()
        }.flatten().distinctBy { it.repositoryData.url to it.plugin.url }

        val providerLang = activity.getApiProviderLangSettings()
        //Log.i(TAG, "providerLang => ${providerLang.toJson()}")

        // Iterate online repos and returns not downloaded plugins
        val notDownloadedPlugins = onlinePlugins.mapNotNull { onlineData ->
            val sitePlugin = onlineData.plugin
            val tvtypes = sitePlugin.tvTypes ?: listOf()

            //Don't include empty urls
            if (sitePlugin.url.isBlank()) {
                return@mapNotNull null
            }
            if (sitePlugin.repositoryUrl.isNullOrBlank()) {
                return@mapNotNull null
            }

            //Omit already existing plugins
            if (getPluginPath(activity, sitePlugin.internalName, onlineData.repositoryData.url).exists()) {
                Log.i(TAG, "Skip > ${sitePlugin.internalName}")
                return@mapNotNull null
            }

            //Omit non-NSFW if mode is set to NSFW only
            if (mode == AutoDownloadMode.NsfwOnly) {
                if (!tvtypes.contains(TvType.NSFW.name)) {
                    return@mapNotNull null
                }
            }
            //Omit NSFW, if disabled
            if (!settingsForProvider.enableAdult) {
                if (tvtypes.contains(TvType.NSFW.name)) {
                    return@mapNotNull null
                }
            }

            //Omit lang not selected on language setting
            if (mode == AutoDownloadMode.FilterByLang) {
                val lang = sitePlugin.language ?: return@mapNotNull null
                //If set to 'universal', don't skip any language
                if (!providerLang.contains(AllLanguagesName) && !providerLang.contains(lang)) {
                    return@mapNotNull null
                }
                //Log.i(TAG, "sitePlugin lang => $lang")
            }

            val savedData = PluginData(
                url = sitePlugin.url,
                internalName = sitePlugin.internalName,
                isOnline = true,
                filePath = "",
                version = sitePlugin.version
            )
            OnlinePluginData(savedData, onlineData)
        }
        //Log.i(TAG, "notDownloadedPlugins => ${notDownloadedPlugins.toJson()}")

        // Audit-27: total ceiling for one auto-download run.
        // Per-file caps alone let a repository list queue
        // hundreds of plugins (gigabytes, hours of dex loads)
        // from one settings toggle. Unknown sizes count as a
        // typical plugin so they cannot bypass the budget.
        val maxAutoPlugins = 100
        val maxAutoBytes = 300_000_000L
        var autoBytes = 0L
        val cappedPlugins = notDownloadedPlugins.filter { pluginData ->
            val size = pluginData.onlineData.plugin.fileSize
                ?.takeIf { it > 0 } ?: 5_000_000L
            if (autoBytes + size > maxAutoBytes) {
                false
            } else {
                autoBytes += size
                true
            }
        }.take(maxAutoPlugins)
        if (cappedPlugins.size < notDownloadedPlugins.size) {
            Log.w(
                TAG,
                "Auto-download capped: ${cappedPlugins.size}/" +
                    "${notDownloadedPlugins.size} plugins, $autoBytes bytes"
            )
        }

        cappedPlugins.amapLimited(4) { pluginData -> // Audit-26 #61
            downloadPlugin(
                activity,
                pluginData.onlineData.plugin.url,
                pluginData.onlineData.plugin.fileHash,
                pluginData.savedData.internalName,
                pluginData.onlineData.repositoryData.url,
                !pluginData.isDisabled
            ).let { success ->
                if (success)
                    newDownloadPlugins.add(pluginData.onlineData.plugin.name)
            }
        }

        main {
            val uitext = txt(R.string.plugins_downloaded, newDownloadPlugins.size)
            createNotification(activity, uitext, newDownloadPlugins)
        }

        // ioSafe {
        afterPluginsLoadedEvent.invoke(false)
        // }

        Log.i(TAG, "Plugin download done!")
    }

    @Throws
    private fun assertNonRecursiveCallstack() {
        if (Thread.currentThread().stackTrace.any {
                it.methodName == "loadPlugin" || it.methodName == "loadPluginLocked"
            }) {
            throw Error("You tried to call a function that will recursively call loadPlugin, this will cause crashes or memory leaks. Do not do this, there is better ways to implement the feature than reloading plugins. Are you sure you read the compile error or docs?")
        }
    }

    /**
     * Use updateAllOnlinePluginsAndLoadThem
     *
     * DO NOT USE THIS IN A PLUGIN! It may case an infinite recursive loop lagging or crashing everyone's devices.
     * If you use it from a plugin, do not expect a stable jvmName, SO DO NOT USE IT!
     */
    @Suppress("FunctionName")
    @InternalAPI
    @Throws
    suspend fun ___DO_NOT_CALL_FROM_A_PLUGIN_loadAllOnlinePlugins(context: Context) {
        assertNonRecursiveCallstack()
        // Audit-24 #30: safe mode gated only local plugins;
        // online plugins (the usual crash-loop culprit) still
        // loaded and updated.
        if (isSafeMode()) {
            Log.w(TAG, "Skipping online plugins: safe mode")
            loadedOnlinePlugins = true
            return
        }


        // Audit-9 #1: restore any plugin whose file is missing
        // but whose .bak survived — an update interrupted between
        // parking and swapping (process death, power loss) must
        // not lose the plugin.
        val onlinePlugins = getPluginsOnline()
            .filterNot { it.filePath in disabledOnlinePluginPaths }
        for (pluginData in onlinePlugins) {
            val pluginFile = File(pluginData.filePath)
            // Audit-10 #10: a leftover ".new" staging file from
            // an interrupted download is never a loadable
            // plugin — delete it instead of letting it sit in
            // the plugin folder forever. Audit-11 #6: unless a
            // download is writing it right now.
            val stagingCandidate = File(pluginFile.parentFile, pluginFile.name + ".new")
            if (!inFlightStagingFiles.contains(stagingCandidate.absolutePath)) {
                stagingCandidate.delete()
            }
            if (!pluginFile.exists()) {
                val bakFile = File(pluginFile.parentFile, pluginFile.name + ".bak")
                if (bakFile.exists()) {
                    try {
                        Files.move(
                            bakFile.toPath(),
                            pluginFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING
                        )
                    } catch (e: Exception) {
                        logError(e)
                    }
                }
            }
        }

        // Perf #1: dex loading 16 plugins at once spikes
        // CPU/RAM on weak STBs at startup; load in waves of 4.
        // No plugin is skipped, only staged.
        Log.i(TAG, "Loading ${onlinePlugins.size} online plugin(s), max 4 at a time")
        onlinePlugins.amapLimited(4) { pluginData ->
            loadPlugin(
                context,
                File(pluginData.filePath),
                pluginData
            )
        }
    }

    /**
     * Reloads all local plugins and forces a page update, used for hot reloading with deployWithAdb
     *
     * DO NOT USE THIS IN A PLUGIN! It may case an infinite recursive loop lagging or crashing everyone's devices.
     * If you use it from a plugin, do not expect a stable jvmName, SO DO NOT USE IT!
     */
    @Suppress("FunctionName")
    @InternalAPI
    @Throws
    suspend fun ___DO_NOT_CALL_FROM_A_PLUGIN_hotReloadAllLocalPlugins(activity: FragmentActivity?) {
        assertNonRecursiveCallstack()

        Log.d(TAG, "Reloading all local plugins!")
        if (activity == null) return
        // Audit-23 #34: the browsable cloudstreamapp: deep link
        // reaches this reload, so any app or web page could
        // resurrect the very local plugin safe mode exists to
        // keep unloaded after a crash loop.
        if (isSafeMode()) {
            Log.w(TAG, "Skipping local plugin hot reload: safe mode")
            return
        }
        getPluginsLocal().forEach {
            unloadPlugin(it.filePath)
        }
        ___DO_NOT_CALL_FROM_A_PLUGIN_loadAllLocalPlugins(activity, true)
    }

    /**
     * @param forceReload see afterPluginsLoadedEvent, basically a way to load all local plugins
     * and reload all pages even if they are previously valid
     *
     * DO NOT USE THIS IN A PLUGIN! It may case an infinite recursive loop lagging or crashing everyone's devices.
     * If you use it from a plugin, do not expect a stable jvmName, SO DO NOT USE IT!
     */
    // Audit-26 #62: serializes local load/unload so rapid
    // toggle flips cannot interleave load-after-unload.
    private val localPluginMutex = Mutex()

    suspend fun unloadAllLocalPlugins() {
        localPluginMutex.withLock {
            getPluginsLocal().forEach { unloadPlugin(it.filePath) }
        }
    }

    @Suppress("FunctionName")
    @InternalAPI
    @Throws
    suspend fun ___DO_NOT_CALL_FROM_A_PLUGIN_loadAllLocalPlugins(
        context: Context,
        forceReload: Boolean
    ) = localPluginMutex.withLock {
        loadAllLocalPluginsLocked(context, forceReload)
    }

    private suspend fun loadAllLocalPluginsLocked(context: Context, forceReload: Boolean) {
        assertNonRecursiveCallstack()

        // Audit-23 #34: safe mode must gate every entry point,
        // not only MainActivity startup.
        if (isSafeMode()) {
            Log.w(TAG, "Skipping local plugins: safe mode")
            loadedLocalPlugins = true
            return
        }

        val dir = File(LOCAL_PLUGINS_PATH)

        if (!dir.exists()) {
            val res = dir.mkdirs()
            if (!res) {
                Log.w(TAG, "Failed to create local directories")
                // We have tried to load local plugins, but exit early.
                // This needs to be true to prevent the downloader waiting for plugins.
                loadedLocalPlugins = true
                return
            }
        }

        val sortedPlugins = dir.listFiles()

        // Audit-3 #13: local plugins are code from shared storage
        // executed with full app access and no integrity check, and
        // any app with storage permission can write into this
        // folder. They now load only when the user explicitly opted
        // in (Settings > General > Extensions, default off).
        if (!sortedPlugins.isNullOrEmpty()) {
            val localEnabled = try {
                androidx.preference.PreferenceManager
                    .getDefaultSharedPreferences(context)
                    .getBoolean("local_plugins_enabled", false)
            } catch (e: Exception) {
                logError(e)
                false
            }
            if (!localEnabled) {
                Log.w(
                    TAG,
                    "Skipping ${sortedPlugins.size} local plugin(s): local plugins are disabled"
                )
                loadedLocalPlugins = true
                return
            }
        }
        // Always sort plugins alphabetically for reproducible results

        Log.d(TAG, "Files in '${LOCAL_PLUGINS_PATH}' folder: ${sortedPlugins?.size}")

        // Owner order: no config silently surviving uninstall.
        // Copies used to live in getExternalFilesDir, which on
        // some STB/SD setups outlives uninstall and resurrects
        // old plugins on reinstall. Internal filesDir is
        // deleted with the app and satisfies the Android 14+
        // dex read-only requirement the same way.
        // Clean legacy copies left in external storage by
        // pre-v4.9.42 versions; they can outlive uninstall
        // on some STB/SD setups and resurrect old plugins.
        try {
            context.getExternalFilesDir(null)?.let {
                File(it, "plugins").deleteRecursively()
            }
        } catch (_: Exception) {
        }
        val pluginDirectory = File(context.filesDir, "plugins_local")
        if (!pluginDirectory.exists()) {
            pluginDirectory.mkdirs() // Ensure the plugins directory exists
        }

        // Slim #11: the local list used to be deleted up
        // front and rewritten record by record on every
        // load, even when nothing changed. Keep the stored
        // list, let setPluginData skip identical records,
        // and prune afterwards only the pre-existing
        // records that no longer load (deleted/oversized/
        // broken files) — the same final list as before,
        // with zero writes when nothing changed. Records
        // added concurrently during the load are not in
        // the snapshot and survive the prune.
        val localSnapshotPaths =
            getPluginsLocal().map { it.filePath }.toSet()
        val localLoadCancelled =
            java.util.concurrent.atomic.AtomicBoolean(false)

        val loadedLocalPaths = sortedPlugins?.sortedBy { it.name }
            ?.amapLimited(4) { file -> // Perf #1: staged local load
            try {
                // Audit-27: same size ceiling as online
                // plugins. The shared folder is writable by
                // other apps; an unbounded copy (and byte
                // compare) of a huge file filled the disk /
                // stalled startup before any load check ran.
                if (file.length() >
                    RepositoryManager.MAX_PLUGIN_FILE_SIZE_BYTES
                ) {
                    Log.w(TAG, "Skipping oversized local plugin: ${file.name}")
                    return@amapLimited null
                }
                val destinationFile = File(pluginDirectory, file.name)

                // Only copy the file if the destination file doesn't exist or if
                // its content differs. Audit-6 #30: length + mtime
                // used to decide "unchanged" — both are settable by
                // any app with storage access, so a same-size swap
                // of the copy in the shared external folder went
                // unnoticed and the tampered copy kept loading
                // (local plugins have no stored hash anchor).
                // Plugin files are a few MB; comparing SHA-256 is
                // cheap and definitive. A hash failure counts as
                // "changed" (re-copy from the source).
                // Audit-26 #62: size first, then a streaming
                // byte compare with early exit — hashing BOTH
                // files fully (the old way) read every byte
                // twice even when sizes already differed.
                val needsCopy = !destinationFile.exists() ||
                    destinationFile.length() != file.length() ||
                    !runCatching { filesContentEqual(destinationFile, file) }
                        .getOrDefault(false)
                if (needsCopy) {
                    // Copy via temp + move: copyTo(overwrite)
                    // truncated the destination in place, so a
                    // crash mid-copy (or overwriting a mapped
                    // dex) corrupted the installed copy.
                    val tmp = File(pluginDirectory, file.name + ".tmp")
                    try {
                        file.inputStream().use { input ->
                            tmp.outputStream().use { output ->
                                // Bounded copy: the source can
                                // grow after the length check.
                                val buffer = ByteArray(64 * 1024)
                                var total = 0L
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    total += read
                                    require(
                                        total <= RepositoryManager
                                            .MAX_PLUGIN_FILE_SIZE_BYTES
                                    ) { "Local plugin too large: ${file.name}" }
                                    output.write(buffer, 0, read)
                                }
                            }
                        }
                        try {
                            Files.move(
                                tmp.toPath(), destinationFile.toPath(),
                                StandardCopyOption.REPLACE_EXISTING,
                                StandardCopyOption.ATOMIC_MOVE
                            )
                        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                            Files.move(
                                tmp.toPath(), destinationFile.toPath(),
                                StandardCopyOption.REPLACE_EXISTING
                            )
                        }
                    } finally {
                        tmp.delete()
                    }
                    destinationFile.setLastModified(file.lastModified())
                }

                // Load the plugin after it has been copied
                if (maybeLoadPlugin(context, destinationFile)) {
                    destinationFile.absolutePath
                } else {
                    null
                }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) {
                    localLoadCancelled.set(true)
                }
                Log.e(TAG, "Failed to copy the file")
                logError(t)
                null
            }
        }?.filterNotNull()?.toSet() ?: emptySet()

        if (!localLoadCancelled.get()) {
            lock.withLock {
                val current = getPluginsLocal()
                val pruned = current.filter {
                    it.filePath !in localSnapshotPaths ||
                        it.filePath in loadedLocalPaths
                }
                if (pruned.size != current.size) {
                    setKey(PLUGINS_KEY_LOCAL, pruned)
                }
            }
        }

        loadedLocalPlugins = true
        afterPluginsLoadedEvent.invoke(forceReload)
    }

    /** @return true if safe mode is enabled in any possible way. */
    fun isSafeMode(): Boolean {
        return checkSafeModeFile() || lastError != null
    }

    /**
     * This can be used to override any extension loading to fix crashes!
     * @return true if safe mode file is present
     **/
    fun checkSafeModeFile(): Boolean {
        return safe {
            val folder = File(CLOUD_STREAM_FOLDER)
            if (!folder.exists()) return@safe false
            val files = folder.listFiles { _, name ->
                name.equals("safe", ignoreCase = true)
            }
            files?.any()
        } ?: false
    }

    /**
     * @return True if successful, false if not
     * */
    // Audit-27: load takes the same per-file lock as
    // delete/update. Without it a load racing a delete
    // registered the plugin after the delete finished (ghost
    // providers from a deleted dex), and a load racing an
    // update could read the file mid-swap. Callers already
    // holding the lock use loadPluginLocked directly.
    internal suspend fun loadPlugin(
        context: Context,
        file: File,
        data: PluginData
    ): Boolean = try {
        withPluginFileLock(file.absolutePath) {
            loadPluginLocked(context, file, data)
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: IllegalStateException) {
        Log.w(TAG, "Plugin load skipped: ${e.message}")
        false
    }

    internal suspend fun loadPluginLocked(
        context: Context,
        file: File,
        data: PluginData
    ): Boolean {
        // Audit-24 #41: last gate — every caller path.
        if (isSafeMode()) {
            Log.w(TAG, "Skipping plugin load: safe mode")
            return false
        }
        val fileName = file.nameWithoutExtension
        val filePath = file.absolutePath

        // Audit-3 #14: refuse a duplicate load BEFORE instantiating
        // the plugin. The old flow instantiated + registered data
        // first and only then checked, outside the plugins lock, so
        // two parallel loads of the same file could both run the
        // plugin's constructor and load() side effects.
        // Audit-15 #15: claim the path atomically with the
        // duplicate check — a concurrent load of the same
        // file now skips here instead of instantiating the
        // plugin a second time.
        // Slim #11: the claim now also runs BEFORE the
        // load-time SHA-256 re-hash (and before queueing
        // for a load permit): an already loaded/loading
        // plugin used to pay a full file hash — plus a
        // .bak hash on mismatch — only to be skipped.
        // The in-memory plugin keeps running either way,
        // so skipping earlier changes no trust decision.
        val claimed = synchronized(plugins) {
            if (plugins.containsKey(filePath)) false
            else loadingPluginPaths.add(filePath)
        }
        if (!claimed) {
            Log.i(TAG, "Plugin already loaded or loading, skipping: $fileName")
            return true
        }
        currentlyLoadingSet.add(fileName)
        Log.i(TAG, "Loading plugin: $data")

        // Slim #11: see pluginLoadSemaphore — at most 4
        // plugin loads execute at once across all paths.
        val reentrant = kotlin.coroutines.coroutineContext[
            PluginLoadPermitElement
        ] != null
        var permitAcquired = false
        try {
            if (!reentrant) {
                pluginLoadSemaphore.acquire()
                permitAcquired = true
            }
            return kotlinx.coroutines.withContext(
                PluginLoadPermitElement()
            ) {
                loadPluginClaimed(context, file, data)
            }
        } finally {
            if (permitAcquired) pluginLoadSemaphore.release()
            // Audit-15 #15: release the claim on every exit.
            // The claimed body also releases it in its own
            // finally (tombstone handling lives there);
            // removing twice is harmless, and this outer
            // release covers the hash-phase early returns
            // and cancellation while queueing for a permit.
            synchronized(plugins) { loadingPluginPaths.remove(filePath) }
            currentlyLoadingSet.remove(fileName)
        }
    }

    private suspend fun loadPluginClaimed(
        context: Context,
        file: File,
        data: PluginData
    ): Boolean {
        val fileName = file.nameWithoutExtension
        val filePath = file.absolutePath

        // Fork fix (audit #9): refuse a file whose bytes no longer
        // match the hash verified when it was downloaded.
        val storedHash = getStoredPluginHash(filePath)
        if (storedHash != null) {
            // Audit-4 #48: the Audit-3 #15 shortcut (same length +
            // mtime = skip the re-hash) is removed — length and
            // mtime are both attacker-controllable on a file that
            // was swapped with same-size content, which silently
            // defeated this integrity check. Plugin files are a
            // few MB, so a full SHA-256 on load is cheap; always
            // hash and compare.
            val actualHash = runCatching { sha256(file) }.getOrNull()
            if (actualHash != storedHash) {
                // Audit-26 #64: file swap and anchor store are
                // not atomic together — death between them
                // pairs the new file with the old anchor (or
                // vice versa) and the plugin was refused
                // forever while its .bak sat unused. If the
                // parked .bak matches the anchor, restore it
                // and load that instead.
                val bakFile = File(file.parentFile, file.name + ".bak")
                val bakHash = if (bakFile.exists()) {
                    runCatching { sha256(bakFile) }.getOrNull()
                } else null
                if (bakHash != null && bakHash == storedHash) {
                    Log.w(TAG, "Restoring $fileName from .bak matching anchor")
                    val restored = runCatching {
                        Files.move(
                            bakFile.toPath(), file.toPath(),
                            StandardCopyOption.REPLACE_EXISTING
                        )
                    }.isSuccess
                    if (!restored) {
                        currentlyLoadingSet.remove(fileName)
                        return false
                    }
                } else {
                    Log.e(
                        TAG,
                        "Refusing to load plugin $fileName: file hash mismatch"
                    )
                    currentlyLoadingSet.remove(fileName)
                    return false
                }
            }
        } else if (!data.isOnline) {
            Log.w(TAG, "Loading local plugin $fileName without integrity verification")
        } else {
            // Audit-6 #27: no anchor because the anchor STORE is
            // unreadable is not the same as no anchor because the
            // repository never provided one — refuse the load
            // instead of running unverifiable code.
            if (pluginHashStoreCorrupt) {
                Log.e(
                    TAG,
                    "Refusing to load online plugin $fileName: stored integrity anchors could not be read"
                )
                currentlyLoadingSet.remove(fileName)
                return false
            }
            // Audit sesi 15 #11: verified download paths always store
            // an anchor, so an online plugin without one is worth a
            // visible warning instead of silent trust.
            Log.w(TAG, "Loading online plugin $fileName without a stored integrity anchor")
        }

        var loadedInstance: BasePlugin? = null
        return try {
            // In case of Android 14+ then
            try {
                // Set the file as read-only and log if it fails
                if (!file.setReadOnly()) {
                    Log.e(TAG, "Failed to set read-only on plugin file: ${file.name}")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to set dex as read-only")
                logError(t)
            }

            val loader = PathClassLoader(filePath, context.classLoader)
            var manifest: BasePlugin.Manifest
            loader.getResourceAsStream("manifest.json").use { stream ->
                if (stream == null) {
                    Log.e(TAG, "Failed to load plugin  $fileName: No manifest found")
                    // Fork fix (audit #11): this early return bypassed the
                    // currentlyLoading reset, leaving a stale loading state.
                    currentlyLoadingSet.remove(fileName)
                    return false
                }
                // Audit-25 #41: bound the manifest read; a
                // hostile .cs3 could carry a huge manifest.json
                // and OOM the load. Real manifests are <1 KB.
                val manifestBytes = stream.readNBytesCompat(64 * 1024 + 1)
                if (manifestBytes.size > 64 * 1024) {
                    Log.e(TAG, "Failed to load plugin  $fileName: manifest too large")
                    currentlyLoadingSet.remove(fileName)
                    return false
                }
                manifest = parseJson<BasePlugin.Manifest>(
                    manifestBytes.toString(Charsets.UTF_8)
                )
            }

            val name: String = manifest.name ?: "NO NAME".also {
                Log.d(TAG, "No manifest name for ${data.internalName}")
            }
            val version: Int = manifest.version ?: PLUGIN_VERSION_NOT_SET.also {
                Log.d(TAG, "No manifest version for ${data.internalName}")
            }

            @Suppress("UNCHECKED_CAST")
            val pluginClass: Class<*> =
                loader.loadClass(manifest.pluginClassName) as Class<out BasePlugin?>
            val pluginInstance: BasePlugin =
                pluginClass.getDeclaredConstructor().newInstance() as BasePlugin
            loadedInstance = pluginInstance

            if (synchronized(plugins) { plugins.containsKey(filePath) }) {
                Log.i(TAG, "Plugin with name $name already exists")
                currentlyLoadingSet.remove(fileName)
                return true
            }

            pluginInstance.filename = file.absolutePath
            if (manifest.requiresResources) {
                Log.d(TAG, "Loading resources for ${data.internalName}")
                // based on https://stackoverflow.com/questions/7483568/dynamic-resource-loading-from-other-apk
                val assets = AssetManager::class.java.getDeclaredConstructor().newInstance()
                val addAssetPath =
                    AssetManager::class.java.getMethod("addAssetPath", String::class.java)
                addAssetPath.invoke(assets, file.absolutePath)

                @Suppress("DEPRECATION")
                (pluginInstance as? Plugin)?.resources = Resources(
                    assets,
                    context.resources.displayMetrics,
                    context.resources.configuration
                )
            }
            synchronized(plugins) {
                plugins[filePath] = pluginInstance
            }
            synchronized(classLoaders) {
                classLoaders[loader] = pluginInstance
            }
            synchronized(urlPlugins) {
                // Audit-26 #70: twin plugins (same URL, two
                // repos) overwrote each other; keep the first
                // and remember every plugin's URL so unload
                // can re-point to a surviving twin.
                pluginUrls[filePath] = data.url ?: filePath
                if (!urlPlugins.containsKey(data.url ?: filePath)) {
                    urlPlugins[data.url ?: filePath] = pluginInstance
                }
            }
            if (pluginInstance is Plugin) {
                pluginInstance.load(context)
            } else {
                pluginInstance.load()
            }
            // Audit-27: an unload that raced this load wins —
            // do not persist or keep a ghost registration.
            if (unloadRequestedPaths.remove(filePath)) {
                Log.i(TAG, "Unload requested during load, unloading: $fileName")
                unloadPlugin(filePath)
                currentlyLoadingSet.remove(fileName)
                return true
            }
            // Audit-25 #12: persist the plugin record only after
            // load() succeeded — writing it before meant a plugin
            // whose load() threw was still registered with the new
            // version, so update checks considered it installed.
            setPluginData(data.copy(version = version))
            Log.i(TAG, "Loaded plugin ${data.internalName} successfully")
            currentlyLoadingSet.remove(fileName)
            true
        } catch (e: Throwable) {
            // Audit sesi 15 #12: roll back the registration. The
            // instance enters all three maps before load() runs, so a
            // plugin whose load() threw used to stay registered, look
            // loaded, and block every retry via the duplicate check.
            loadedInstance?.let { instance ->
                // Audit-26 #12: load() may have registered
                // providers/extractors/actions before throwing;
                // removing only the plugin maps left those ghost
                // entries searchable/playable with no plugin
                // behind them. Mirror unloadPlugin's sweep.
                APIHolder.apis
                    .filter { it.sourcePlugin == instance.filename }
                    .forEach { removePluginMapping(it) }
                APIHolder.allProviders.withLock {
                    APIHolder.allProviders.removeAll {
                        it.sourcePlugin == instance.filename
                    }
                }
                extractorApis.withLock {
                    extractorApis.removeAll {
                        it.sourcePlugin == instance.filename
                    }
                }
                VideoClickActionHolder.allVideoClickActions.withLock {
                    VideoClickActionHolder.allVideoClickActions.removeAll {
                        it.sourcePlugin == instance.filename
                    }
                }
                synchronized(plugins) {
                    if (plugins[filePath] === instance) plugins.remove(filePath)
                }
                synchronized(classLoaders) {
                    classLoaders.entries.removeAll { it.value === instance }
                }
                synchronized(urlPlugins) {
                    pluginUrls.remove(filePath)
                    urlPlugins.entries.removeAll { it.value === instance }
                }
            }
            // Audit-27: cancellation (e.g. the deferred-load
            // timeout in DownloadQueueService) is not a load
            // failure. Swallowing it returned false, marked
            // deferred plugins loaded, and left a half-loaded
            // set looking complete. Rollback above still runs.
            if (e is kotlinx.coroutines.CancellationException) {
                currentlyLoadingSet.remove(fileName)
                throw e
            }
            Log.e(TAG, "Failed to load $file: ${Log.getStackTraceString(e)}")
            showToast(
                // context.getActivity(), // we are not always on the main thread
                context.getString(R.string.plugin_load_fail).format(fileName),
                Toast.LENGTH_LONG
            )
            currentlyLoadingSet.remove(fileName)
            false
        } finally {
            // Audit-15 #15: release the load claim on every
            // exit (success, early return, failure).
            synchronized(plugins) { loadingPluginPaths.remove(filePath) }
            // Audit-27: a tombstone that landed after the
            // post-load check (during setPluginData) still
            // wins; one for a failed load is just dropped so
            // it cannot kill the next legitimate load.
            if (unloadRequestedPaths.remove(filePath) &&
                synchronized(plugins) { plugins.containsKey(filePath) }
            ) {
                unloadPlugin(filePath)
            }
        }
    }

    fun unloadPlugin(absolutePath: String) {
        Log.i(TAG, "Unloading plugin: $absolutePath")
        val plugin = synchronized(plugins) { plugins[absolutePath] }
        if (plugin == null) {
            // Audit-27: if a load of this path is in flight,
            // leave a tombstone it consumes after load()
            // instead of registering a ghost.
            val loading = synchronized(plugins) {
                loadingPluginPaths.contains(absolutePath)
            }
            if (loading) unloadRequestedPaths.add(absolutePath)
            Log.w(TAG, "Couldn't find plugin $absolutePath")
            return
        }

        try {
            plugin.beforeUnload()
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to run beforeUnload $absolutePath: ${Log.getStackTraceString(e)}")
        }

        // remove all registered apis
        APIHolder.apis.filter { api -> api.sourcePlugin == plugin.filename }.forEach {
            removePluginMapping(it)
        }

        APIHolder.allProviders.withLock {
            APIHolder.allProviders.removeAll { provider -> provider.sourcePlugin == plugin.filename }
        }

        extractorApis.withLock {
            extractorApis.removeAll { provider -> provider.sourcePlugin == plugin.filename }
        }

        VideoClickActionHolder.allVideoClickActions.withLock {
            VideoClickActionHolder.allVideoClickActions.removeAll { action -> action.sourcePlugin == plugin.filename }
        }

        synchronized(classLoaders) {
            classLoaders.values.removeIf { v -> v == plugin }
        }

        synchronized(plugins) {
            plugins.remove(absolutePath)
        }

        synchronized(urlPlugins) {
            val url = pluginUrls.remove(absolutePath)
            if (url != null && urlPlugins[url] == plugin) {
                urlPlugins.remove(url)
                // Re-point to a surviving twin with same URL.
                val twinPath = pluginUrls.entries
                    .firstOrNull { it.value == url }?.key
                val twin = twinPath?.let {
                    synchronized(plugins) { plugins[it] }
                }
                if (twin != null) urlPlugins[url] = twin
            } else {
                urlPlugins.values.removeIf { v -> v == plugin }
            }
        }
    }

    /**
     * Spits out a unique and safe filename based on name.
     * Used for repo folders (using repo url) and plugin file names (using internalName)
     * */
    fun getPluginSanitizedFileName(name: String): String {
        return sanitizeFilename(
            name,
            true
        ) + "." + name.hashCode()
    }

    /**
     * This should not be changed as it is used to also detect if a plugin is installed!
     **/
    fun getPluginPath(
        context: Context,
        internalName: String,
        repositoryUrl: String
    ): File {
        val folderName = getPluginSanitizedFileName(repositoryUrl) // Guaranteed unique
        val fileName = getPluginSanitizedFileName(internalName)
        return File("${context.filesDir}/${ONLINE_PLUGINS_FOLDER}/${folderName}/$fileName.cs3")
    }

    suspend fun downloadPlugin(
        activity: Activity,
        pluginUrl: String,
        pluginHash: String?,
        internalName: String,
        repositoryUrl: String,
        loadPlugin: Boolean
    ): Boolean {
        val file = getPluginPath(activity, internalName, repositoryUrl)
        return downloadPlugin(activity, pluginUrl, pluginHash, internalName, file, loadPlugin)
    }

    // Audit-8 #2: restore the parked .bak + the previous anchor
    // and reload the old plugin — the legacy-path counterpart of
    // rollbackPluginUpdate on the Compose path (Audit-6 #9 /
    // Audit-7 #5), which this path never had.
    private suspend fun rollbackLegacyPluginUpdate(
        activity: Context,
        file: File,
        backupFile: File?,
        previousAnchor: String?,
        data: PluginData,
    ) {
        try {
            // Audit-10 #12: restore the anchor BEFORE the file.
            // File-first left a death window pairing the old
            // (working) file with the NEW anchor — a permanent
            // hash-mismatch refusal the startup sweep cannot
            // see because the file exists. Anchor-first leaves
            // at worst the already-failed new file refused.
            if (previousAnchor != null) {
                storePluginHash(file.absolutePath, previousAnchor)
            } else {
                removePluginHash(file.absolutePath)
            }
            file.delete()
            if (backupFile != null && backupFile.exists()) {
                Files.move(
                    backupFile.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            if (file.exists()) {
                loadPluginLocked(activity, file, data)
            }
        } catch (e: Exception) {
            logError(e)
        }
    }

    suspend fun downloadPlugin(
        activity: Activity,
        pluginUrl: String,
        pluginHash: String?,
        internalName: String,
        file: File,
        loadPlugin: Boolean,
    ): Boolean = try {
        trackPluginDownload(file.absolutePath) {
            withPluginFileLock(file.absolutePath) {
                downloadPluginLocked(activity, pluginUrl, pluginHash, internalName, file, loadPlugin)
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: IllegalStateException) {
        Log.w(TAG, "Plugin download skipped: ${e.message}")
        false
    }

    private suspend fun downloadPluginLocked(
        activity: Activity,
        pluginUrl: String,
        pluginHash: String?,
        internalName: String,
        file: File,
        loadPlugin: Boolean,
    ): Boolean {
        // Audit-8 #2: give this path the same .bak rollback the
        // Compose path got in Audit-6 #9 — a verified-but-
        // unloadable update (newer plugin API, corrupt inner
        // manifest, missing class) used to destroy the working
        // plugin permanently here.
        //
        // Audit-9 #1: Audit-8 parked the installed file BEFORE
        // the download, leaving the plugin path EMPTY for the
        // whole transfer — a process death in that window lost
        // the plugin with no recovery. Mirror the Compose order
        // instead: download+verify into a staging file first,
        // park only for the swap, then move staging into place.
        val backupFile = file.parentFile?.let { File(it, file.name + ".bak") }
        val previousAnchor = storedPluginHash(file.absolutePath)
        val stagingFile = file.parentFile?.let { File(it, file.name + ".new") }
        var parked = false
        // Built up here (was: after the download) so the rollback
        // below can reload with it; newFile IS file on success.
        val data = PluginData(
            internalName,
            pluginUrl,
            true,
            file.absolutePath,
            PLUGIN_VERSION_NOT_SET
        )
        try {
            Log.d(TAG, "Downloading plugin: $pluginUrl to ${file.absolutePath}")
            // Audit-7 #25: normalize the manifest hash ONCE here
            // — the legacy path used to pass the raw spelling to
            // both the download check and the stored anchor, so
            // an uppercase hex or a "SHA-256:<hex>" spelling
            // (both fine on the Compose path since Audit-6 #7)
            // mismatched the computed lowercase sha256 forever.
            //
            // Audit-8 #5: the Audit-7 normalization stripped the
            // algorithm prefix and produced a BARE hex, but both
            // consumers compare against RepositoryManager.sha256()
            // which returns "sha256-<hex>" — so colon spellings
            // ("sha256:<hex>") could NEVER match and every plugin
            // from such a repository failed to install/update on
            // this path forever. Normalize to the canonical
            // "sha256-<hex>" form the consumers expect; anything
            // that is not a 64-char hex passes through unchanged
            // (and keeps failing closed, as before).
            val normalizedHash = pluginHash?.trim()?.lowercase()?.let { raw ->
                val hex = raw.substringAfterLast(':').substringAfterLast('-').trim()
                if (hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }) {
                    "sha256-$hex"
                } else {
                    raw.takeIf { it.isNotEmpty() }
                }
            }
            // The plugin file needs to be salted with the repository url hash as to allow multiple repositories with the same internal plugin names
            // Audit-9 #1: download+verify into the staging file;
            // the installed plugin stays untouched until the swap.
            // Audit-11 #6: mark the staging file in-flight until
            // this function exits (finally below), so background
            // plugin loads cannot sweep it mid-transfer.
            stagingFile?.let { inFlightStagingFiles.add(it.absolutePath) }
            downloadPluginToFile(activity, pluginUrl, stagingFile ?: file, normalizedHash)
                ?: run {
                    stagingFile?.delete()
                    return false
                }
            if (backupFile != null && file.exists()) {
                parked = try {
                    Files.move(
                        file.toPath(),
                        backupFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                    true
                } catch (e: Exception) {
                    logError(e)
                    false
                }
                if (!parked) {
                    // Cannot swap safely — keep the old plugin.
                    stagingFile?.delete()
                    return false
                }
            }
            if (stagingFile != null) {
                try {
                    Files.move(
                        stagingFile.toPath(),
                        file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                } catch (e: Exception) {
                    logError(e)
                    if (parked) {
                        rollbackLegacyPluginUpdate(
                            activity, file, backupFile, previousAnchor, data
                        )
                    }
                    return false
                }
            }
            val newFile = file

            // Fork fix (audit #9): anchor for the load-time check.
            if (normalizedHash != null) {
                storePluginHash(newFile.absolutePath, normalizedHash)
            } else {
                // Audit-7 #6: this download was accepted WITHOUT
                // a manifest hash, so any anchor stored for the
                // previous file at this path is stale — keeping
                // it made loadPlugin compare the new file against
                // the old file's hash and reject it forever (the
                // repo dropping fileHash from its manifest bricked
                // the plugin at every startup). Clear it.
                removePluginHash(newFile.absolutePath)
            }

            return if (loadPlugin) {
                unloadPlugin(file.absolutePath)
                val loaded = loadPluginLocked(
                    activity,
                    newFile,
                    data
                )
                if (loaded) {
                    backupFile?.delete()
                    true
                } else {
                    // Audit-8 #2: verified but unloadable — the
                    // working plugin comes back instead of being
                    // destroyed.
                    if (parked) {
                        rollbackLegacyPluginUpdate(
                            activity,
                            file,
                            backupFile,
                            previousAnchor,
                            data
                        )
                    } else {
                        // Audit-26 #63: first install that cannot
                        // load left the file + anchor behind —
                        // it looked installed (exists check) but
                        // could never load. Remove both.
                        file.delete()
                        removePluginHash(file.absolutePath)
                    }
                    false
                }
            } else {
                backupFile?.delete()
                setPluginData(data)
                true
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Audit-14 #34: cancellation is not a download
            // failure — the outer catch turned it into a plain
            // "false", so a cancelled update run kept going
            // through the rest of the queue. Roll back the
            // parked file like the failure path, then rethrow.
            if (parked) {
                rollbackLegacyPluginUpdate(activity, file, backupFile, previousAnchor, data)
            }
            throw e
        } catch (e: Exception) {
            if (parked) {
                rollbackLegacyPluginUpdate(activity, file, backupFile, previousAnchor, data)
            }
            logError(e)
            return false
        } finally {
            // Audit-11 #6: transfer (and swap) finished one way
            // or another — the staging file is sweepable again.
            stagingFile?.let { inFlightStagingFiles.remove(it.absolutePath) }
        }
    }

    suspend fun deletePlugin(file: File): Boolean = try {
        withPluginFileLock(file.absolutePath) { deletePluginLocked(file) }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: IllegalStateException) {
        Log.w(TAG, "Plugin delete skipped: ${e.message}")
        false
    }

    private suspend fun deletePluginLocked(file: File): Boolean {
        val list =
            (getPluginsLocal() + getPluginsOnline()).filter { it.filePath == file.absolutePath }

        // Audit-26 #69: only delete registered plugins or
        // files inside the plugin folders with a plugin
        // extension — a stray location string must not become
        // an arbitrary file delete.
        val canonical = runCatching { file.canonicalPath }
            .getOrDefault(file.absolutePath)
        val inPluginDir = canonical.contains(
            "${File.separator}$ONLINE_PLUGINS_FOLDER${File.separator}"
        ) || canonical.contains("${File.separator}plugins${File.separator}")
        val pluginExt = file.extension.equals("cs3", true) ||
            file.extension.equals("zip", true)
        if (list.isEmpty() && !(inPluginDir && pluginExt)) {
            Log.w(TAG, "Refusing to delete non-plugin path: $canonical")
            return false
        }

        return try {
            val pluginFile = File(file.absolutePath)
            // Audit-26 #69: unload BEFORE deleting — beforeUnload
            // and provider teardown may still touch the file,
            // and a loaded plugin must not keep serving from a
            // deleted dex.
            unloadPlugin(file.absolutePath)
            val deleted = pluginFile.delete()
            // Audit-10 #11: confirm the plugin file is really
            // gone BEFORE touching the .bak — deleting the
            // backup first and then failing left a registered
            // plugin with nothing to roll back to.
            if (!deleted && pluginFile.exists()) {
                return false
            }
            // Audit-9 #14: also remove a .bak left behind by an
            // interrupted update, and don't abandon the cleanup
            // when the plugin file was already gone (e.g. only
            // the .bak survived an interrupted update) — the old
            // early false left the data record and the anchor
            // registered forever. Audit-10 #10: the ".new"
            // staging sibling gets the same treatment.
            File(pluginFile.parentFile, pluginFile.name + ".bak").delete()
            // Audit-11 #6: not while an update download is
            // writing this plugin's staging file.
            val deleteStaging = File(pluginFile.parentFile, pluginFile.name + ".new")
            if (!inFlightStagingFiles.contains(deleteStaging.absolutePath)) {
                deleteStaging.delete()
            }
            list.forEach { deletePluginData(it) }
            // Audit-7 #6: drop the deleted plugin's anchor
            // too — orphaned anchors accumulated forever and
            // could later mismatch a different file installed
            // at the same path.
            removePluginHash(file.absolutePath)
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun Context.createNotificationChannel() {
        hasCreatedNotChanel = true
        // Create the NotificationChannel, but only on API 26+ because
        // the NotificationChannel class is new and not in the support library
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = EXTENSIONS_CHANNEL_NAME //getString(R.string.channel_name)
            val descriptionText =
                EXTENSIONS_CHANNEL_DESCRIPT//getString(R.string.channel_description)
            val importance = NotificationManager.IMPORTANCE_LOW
            val channel = NotificationChannel(EXTENSIONS_CHANNEL_ID, name, importance).apply {
                description = descriptionText
            }
            // Register the channel with the system
            val notificationManager: NotificationManager =
                this.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(
        context: Context,
        uitext: UiText,
        extensions: List<String>
    ): Notification? {
        try {

            if (extensions.isEmpty()) return null

            val content = extensions.joinToString(", ")
//        main { // DON'T WANT TO SLOW IT DOWN
            val builder = NotificationCompat.Builder(context, EXTENSIONS_CHANNEL_ID)
                .setAutoCancel(false)
                .setColorized(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setColor(context.colorFromAttribute(R.attr.colorPrimary))
                .setContentTitle(uitext.asString(context))
                //.setContentTitle(context.getString(title, extensionNames.size))
                .setSmallIcon(R.drawable.ic_baseline_extension_24)
                .setStyle(
                    NotificationCompat.BigTextStyle()
                        .bigText(content)
                )
                .setContentText(content)

            if (!hasCreatedNotChanel) {
                context.createNotificationChannel()
            }

            val notification = builder.build()
            // notificationId is a unique int for each notification that you must define
            // Audit-24 #33: POST_NOTIFICATIONS does not exist
            // before API 33; the permission check always
            // denied there and no notification ever showed.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ActivityCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                NotificationManagerCompat.from(context)
                    .notify((System.currentTimeMillis() / 1000).toInt(), notification)
            }
            return notification
        } catch (e: Exception) {
            logError(e)
            return null
        }
    }
}
