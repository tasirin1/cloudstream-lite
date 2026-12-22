package com.lagradost.cloudstream3.ui.settings.extensions

import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.InternalAPI
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.cmap
import com.lagradost.cloudstream3.plugins.PLUGIN_VERSION_NOT_SET
import android.content.Context
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.PluginManager.deletePlugin
import com.lagradost.cloudstream3.plugins.PluginManager.getPluginPath
import com.lagradost.cloudstream3.plugins.PluginManager.unloadPlugin
import com.lagradost.cloudstream3.plugins.RepositoryManager.MAX_PLUGINS_PER_LIST
import com.lagradost.cloudstream3.plugins.RepositoryManager.PREBUILT_REPOSITORIES
import com.lagradost.cloudstream3.plugins.RepositoryManager.addRepository
import com.lagradost.cloudstream3.plugins.RepositoryManager.convertRawGitUrl
import com.lagradost.cloudstream3.plugins.RepositoryManager.parseRepoUrl
import com.lagradost.cloudstream3.plugins.RepositoryManager.removeRepository
import com.lagradost.cloudstream3.plugins.RepositoryManager.upgradeToHttps
import com.lagradost.cloudstream3.plugins.SitePlugin
import com.lagradost.cloudstream3.ui.settings.ApkUpdater
import com.lagradost.cloudstream3.ui.settings.ApkUpdater.isFileDigest
import com.lagradost.cloudstream4.viewmodels.DigestPair
import com.lagradost.cloudstream4.viewmodels.Plugin
import com.lagradost.cloudstream4.viewmodels.PluginDownloadSource
import com.lagradost.cloudstream4.viewmodels.PluginInfo
import com.lagradost.cloudstream4.viewmodels.PluginStatus
import com.lagradost.cloudstream4.viewmodels.RepositoryInfo
import com.lagradost.cloudstream4.viewmodels.RepositoryManager
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

@InternalAPI
object AndroidRepositoryManager : RepositoryManager {
    fun RepositoryInfo.toData() =
        RepositoryData(
            name = name,
            url = url,
            iconUrl = iconUrl,
            description = description
        )

    fun RepositoryData.toInfo() =
        RepositoryInfo(
            name = name,
            url = url,
            iconUrl = iconUrl,
            description = description
        )

    override fun getRepositories(): List<RepositoryInfo> {
        // Audit-26 #60: twin entries (trailing slash, http vs
        // https, prebuilt + user copy) collapse to one.
        return ((getKey<Array<RepositoryData>>(REPOSITORIES_KEY)
            ?: emptyArray()) + PREBUILT_REPOSITORIES)
            .distinctBy {
                com.lagradost.cloudstream3.plugins.RepositoryManager
                    .canonicalRepoUrl(it.url)
            }
            .map { info -> info.toInfo() }
    }

    override suspend fun getPlugins(
        repository: RepositoryInfo,
        repositoryUuid: Uuid
    ): Pair<RepositoryInfo, List<Plugin>> =
        withContext(Dispatchers.IO) {
            val activity =
                CommonActivity.activity ?: throw ErrorLoadingException("No activity found")

            val url = parseRepoUrl(repository.url)
            if (url.isNullOrBlank()) {
                throw ErrorLoadingException(activity.getString(R.string.error_invalid_url))
            }

            // Audit-5 #12: bounded body, then parse the text
            // (RepositoryManager.readTextBounded).
            val parsedRepository = com.lagradost.cloudstream3.utils.AppUtils.parseJson(
                com.lagradost.cloudstream3.plugins.RepositoryManager.readTextBounded(
                    app.get(
                        url = url,
                        cacheTime = 0, // owner: no silent stale repo config
                        cacheUnit = TimeUnit.MINUTES
                    )
                ) ?: throw ErrorLoadingException("Repository manifest too large"),
                com.lagradost.cloudstream3.plugins.Repository::class
            )

            /**
             * No sane repository should be able to DDoS the app when navigating to settings, so
             * we limit this to a maximum of 10
             *
             * Note that this list is on all verified repos = 1, as pluginLists is a list of lists
             * */
            require(parsedRepository.pluginLists.size <= 10)

            // Audit-26 #60: getPlugins is a pure fetch. It used
            // to persist the repository as a side effect, so a
            // shortcode resolving to an already-added repo (or
            // a mere reload) wrote a duplicate/updated entry
            // before the caller could dedupe. Persisting is
            // updateRepositoryInfo's job (onRepositoryAdded).

            val plugins = parsedRepository.pluginLists.cmap { url ->
                /** This should really be a list of size ~ 1 */
                // Audit-5 #12: bounded body, then parse the text.
                com.lagradost.cloudstream3.utils.AppUtils.parseJson(
                    com.lagradost.cloudstream3.plugins.RepositoryManager.readTextBounded(
                        app.get(
                            // Audit-4 #6: plugin-list URLs from inside the
                            // manifest get the same HTTPS upgrade as the
                            // repository entry URL (Audit-3 #11).
                            url = upgradeToHttps(url),
                            cacheTime = 0, // owner: no silent stale repo config
                            cacheUnit = TimeUnit.MINUTES
                        )
                    ) ?: throw ErrorLoadingException("Plugin list too large"),
                    Array<SitePlugin>::class
                )
                    // Audit-4 #30: cap entries per list, see
                    // RepositoryManager.MAX_PLUGINS_PER_LIST.
                    .take(MAX_PLUGINS_PER_LIST)
            }.flatMap { plugins ->
                plugins.filter {
                    it.url.isNotBlank() && it.internalName.isNotBlank() &&
                        it.apiVersion <= 1
                }.map { plugin ->
                    val file = getPluginPath(
                        context = activity,
                        internalName = plugin.internalName,
                        repositoryUrl = url
                    )
                    val language = plugin.language?.trim()
                    Plugin(
                        info = PluginInfo(
                            name = plugin.name,
                            status = plugin.status,
                            internalName = plugin.internalName,
                            version = plugin.version,
                            tvTypes = plugin.tvTypes?.mapNotNull { runCatching { TvType.valueOf(it) }.getOrNull() }
                                ?.toPersistentList()
                                ?: persistentListOf(),
                            authors = plugin.authors.toPersistentList(),
                            iconUrl = plugin.iconUrl,
                            language = if (language.isNullOrBlank()) {
                                null
                            } else {
                                language
                            },
                            description = plugin.description,
                            repositoryUrl = plugin.repositoryUrl
                        ),
                        source = PluginDownloadSource(
                            size = plugin.fileSize,
                            repositoryUrl = url,
                            // Audit-4 #6: the plugin file URL is
                            // fetched verbatim at download time.
                            pluginUrl = upgradeToHttps(plugin.url),
                            internalName = plugin.internalName,
                            digest = plugin.fileHash?.let { hash ->
                                // Audit-3 #2: a hash the repo DID
                                // provide but we cannot parse must
                                // refuse the download, not silently
                                // degrade to "no digest".
                                DigestPair.parse(hash)
                                    ?: throw ErrorLoadingException("Unparseable fileHash for plugin ${plugin.internalName}")
                            }
                        ),
                        status = PluginStatus.Idle,
                        downloadLocation = if (file.exists()) {
                            file.absolutePath
                        } else {
                            null
                        },
                        repository = repositoryUuid,
                    )
                }
            }

            val info = RepositoryInfo(
                iconUrl = parsedRepository.iconUrl,
                url = url,
                name = parsedRepository.name,
                description = parsedRepository.description,
            )
            info to plugins
        }

    /**
     * Audit-6 #9: best-effort rollback of a failed plugin update —
     * removes the unloadable replacement, moves the previously
     * installed file back from its ".bak" parking spot, and
     * restores the anchor that belongs to it (or drops the new
     * anchor when the old file had none).
     */
    // Suspend because the Audit-7 #5 reload calls the suspend
    // PluginManager.loadPlugin; both call sites are in the
    // suspend downloadPlugin below.
    private suspend fun rollbackPluginUpdate(
        file: File,
        backupFile: File?,
        previousAnchor: String?,
        context: Context? = null,
        data: PluginData? = null,
    ) {
        try {
            // Audit-10 #12: anchor before file — see
            // PluginManager.rollbackLegacyPluginUpdate.
            if (previousAnchor != null) {
                PluginManager.storePluginHash(file.absolutePath, previousAnchor)
            } else {
                PluginManager.removePluginHash(file.absolutePath)
            }
            file.delete()
            if (backupFile != null && backupFile.exists()) {
                Files.move(
                    backupFile.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        } catch (_: Exception) {
            // Best effort only: the caller still reports the
            // failed update either way.
        }
        // Audit-7 #5: the previously installed plugin was
        // unloaded before the swap, so restoring its file alone
        // left it missing for the rest of the session (until an
        // app restart). Reload the restored file so the working
        // plugin is actually back. Only when there WAS a backup
        // — a failed first install has nothing to reload.
        if (context != null && data != null &&
            backupFile != null && file.exists()
        ) {
            try {
                PluginManager.loadPluginLocked(context, file, data)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best effort, same as the restore above.
            }
        }
    }

    override suspend fun downloadPlugin(
        source: PluginDownloadSource,
        downloadProgress: (Long, Long?) -> Unit
    ): String {
        // Audit-26 #13: same per-file lock as the legacy path.
        val context0 = CommonActivity.activity
            ?: throw ErrorLoadingException("No activity found")
        val lockFile = getPluginPath(
            context = context0,
            internalName = source.internalName,
            repositoryUrl = source.repositoryUrl
        )
        return PluginManager.trackPluginDownload(lockFile.absolutePath) {
            PluginManager.withPluginFileLock(lockFile.absolutePath) {
                downloadPluginLocked(source, downloadProgress)
            }
        }
    }

    /**
     * The plugin list on screen can be up to 15 minutes stale
     * (getPlugins caches), while the .cs3 at the URL is already
     * a newer build — observed live: list showed MovieBoxHD
     * v191/112 KB, the file was v193/114643 bytes, and install
     * died on the stale size (then would have died on the
     * stale digest). Re-read the repository manifest and
     * plugin lists WITHOUT cache right before downloading and
     * adopt the fresh size/digest/url for this internalName.
     * Any failure falls back to the source as given.
     */
    // Audit-27: update-all downloads many plugins from one
    // repository in parallel; each refreshSource re-fetched
    // the manifest + every plugin list uncached. Cache the
    // fresh lists per repository for a minute, fetched once
    // under a mutex.
    private val refreshCacheMutex = kotlinx.coroutines.sync.Mutex()
    private val refreshCache =
        mutableMapOf<String, Pair<Long, List<SitePlugin>>>()

    private suspend fun freshPluginList(
        repoUrl: String
    ): List<SitePlugin>? {
        // Audit-29 D#12: monotonic clock — a wall-clock jump
        // backwards made the cache age negative and the
        // entry effectively immortal until the clock caught up.
        val now = System.nanoTime()
        synchronized(refreshCache) {
            refreshCache[repoUrl]?.let { (at, plugins) ->
                if ((now - at) / 1_000_000 < 60_000) return plugins
            }
        }
        return refreshCacheMutex.withLock {
            // Re-check: a parallel download may have fetched.
            synchronized(refreshCache) {
                refreshCache[repoUrl]?.let { (at, plugins) ->
                    if ((System.nanoTime() - at) / 1_000_000 < 60_000) {
                        return@withLock plugins
                    }
                }
            }
            val repo = com.lagradost.cloudstream3.utils.AppUtils.parseJson(
                com.lagradost.cloudstream3.plugins.RepositoryManager
                    .readTextBounded(
                        app.get(url = repoUrl, cacheTime = 0)
                    ) ?: return@withLock null,
                com.lagradost.cloudstream3.plugins.Repository::class
            )
            // Audit-29 D#12: >10 lists was silently truncated
            // (getPlugins refuses such a manifest), and a
            // failed list read produced a partial list that
            // was then cached for a minute — refreshSource
            // picked a stale twin or fell back to a stale
            // digest. Partial is failure, never cached.
            if (repo.pluginLists.size > 10) return@withLock null
            val all = mutableListOf<SitePlugin>()
            for (listUrl in repo.pluginLists) {
                val plugins = com.lagradost.cloudstream3.utils.AppUtils
                    .parseJson(
                        com.lagradost.cloudstream3.plugins.RepositoryManager
                            .readTextBounded(
                                app.get(
                                    url = upgradeToHttps(listUrl),
                                    cacheTime = 0
                                )
                            ) ?: return@withLock null,
                        Array<SitePlugin>::class
                    )
                // Audit-30 D5 (bundel Rendah): getPlugins caps
                // each list at MAX_PLUGINS_PER_LIST; this
                // refresh path accumulated every entry of up
                // to 10 lists unbounded.
                all += plugins.take(MAX_PLUGINS_PER_LIST)
            }
            synchronized(refreshCache) {
                // Audit-30 D5 (bundel Rendah): expired entries
                // for other repositories were never evicted.
                val cutoff = System.nanoTime() - 60_000_000_000L
                refreshCache.entries.removeAll { it.value.first < cutoff }
                refreshCache[repoUrl] =
                    System.nanoTime() to all
            }
            all
        }
    }

    private suspend fun refreshSource(
        source: PluginDownloadSource
    ): PluginDownloadSource {
        return try {
            val repoUrl = parseRepoUrl(source.repositoryUrl)
                ?.takeIf { it.isNotBlank() } ?: return source
            val candidates = freshPluginList(repoUrl)
                ?.filter {
                    it.internalName == source.internalName &&
                        it.url.isNotBlank() &&
                        // Audit-30 D5 (bundel Rendah): getPlugins
                        // hides apiVersion > 1 entries; refresh
                        // could still adopt one's url/digest.
                        it.apiVersion <= 1
                }
                ?.takeIf { it.isNotEmpty() } ?: return source
            // Audit-27: pick the right entry when several
            // lists carry the same internalName — the one
            // whose URL matches what the user tapped, else
            // the highest version. firstOrNull took whatever
            // list came first, possibly an older twin.
            val fresh = candidates.firstOrNull {
                upgradeToHttps(it.url) == upgradeToHttps(source.pluginUrl)
            } ?: candidates.maxWithOrNull(
                compareBy({ it.version }, { it.fileSize ?: 0L })
            ) ?: return source
            // Audit-29 D#11: a fresh hash that does not parse
            // silently downgraded the download to NO digest
            // verification. Fail closed with the original
            // source (its digest will mismatch or match,
            // never silently pass) like getPlugins does.
            val freshDigest = fresh.fileHash?.let { DigestPair.parse(it) }
            if (fresh.fileHash != null && freshDigest == null) {
                return source
            }
            source.copy(
                size = fresh.fileSize,
                pluginUrl = upgradeToHttps(fresh.url),
                // Audit-27: no stale-digest fallback. If the
                // fresh entry has no hash, keeping the old
                // digest against the new file just guaranteed
                // a mismatch failure.
                digest = freshDigest
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            source
        }
    }

    private suspend fun downloadPluginLocked(
        givenSource: PluginDownloadSource,
        downloadProgress: (Long, Long?) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val source = refreshSource(givenSource)
        val context = CommonActivity.activity ?: throw ErrorLoadingException("No activity found")
        val file = getPluginPath(
            context = context,
            internalName = source.internalName,
            repositoryUrl = source.repositoryUrl
        )

        // Fork fix (audit sesi 15 #9): anchor the verified digest for
        // the load-time integrity check, like the legacy download path
        // already does. Kept in the "sha256-<hex>" format that
        // RepositoryManager.sha256 produces and loadPlugin compares.
        val anchorHash = source.digest
            // Audit-6 #7: compare spelling-insensitively — the
            // standard name is "SHA-256" since DigestPair.parse
            // normalizes, and this used to miss every spelling
            // but the exact "sha256".
            ?.takeIf {
                it.algorithm.replace("-", "")
                    .equals("sha256", ignoreCase = true)
            }
            ?.let { pair -> "sha256-" + pair.digest.joinToString("") { "%02x".format(it) } }

        /**
         * Before we do anything that needs a network connection,
         * we actually check if we need to update it
         *
         * Because if the file digest is correct, then why do we need to do a network connection?
         * */
        if (isFileDigest(file, source.digest)) {
            // Audit-9 #2: same stale-anchor clearing as below —
            // the file on disk already matches this manifest, so
            // a leftover anchor from an older manifest must not
            // refuse it at load time.
            if (anchorHash != null) {
                PluginManager.storePluginHash(file.absolutePath, anchorHash)
            } else {
                PluginManager.removePluginHash(file.absolutePath)
            }
            // Audit-25 #13: a matching digest only proves the
            // file is current, not that it is loaded (it may
            // have been downloaded without loading, unloaded, or
            // failed earlier). loadPlugin is a no-op success if
            // already loaded, so always run it here too.
            val loaded = PluginManager.loadPluginLocked(
                context = context,
                file = file,
                data = PluginData(
                    internalName = source.internalName,
                    url = source.pluginUrl,
                    isOnline = true,
                    filePath = file.absolutePath,
                    version = PLUGIN_VERSION_NOT_SET
                )
            )
            if (!loaded) {
                throw ErrorLoadingException("Unable to load plugin ${source.internalName}")
            }
            return@withContext file.absolutePath
        }

        val tempFile = File.createTempFile(file.name, ".tmp", context.cacheDir)

        // Audit-4 #32: a failed transfer (network error, digest
        // mismatch, the Audit-4 #8 size ceiling) used to leave
        // the .tmp file behind in the cache dir. The body keeps
        // its indentation; the finally removes the temp file
        // unless the move below consumed it.
        var tempMoved = false
        // Audit-6 #9: where the installed file is parked while
        // its replacement proves it loads, and the anchor that
        // belongs to it (both restored by the rollback below).
        val backupFile = file.parentFile?.let { File(it, file.name + ".bak") }
        val previousAnchor = PluginManager.storedPluginHash(file.absolutePath)
        // Audit-7 #49: built up here (was: just before load) so
        // the move-failure rollback below can also reload the
        // restored plugin, like the load-failure rollback does.
        val pluginData = PluginData(
            internalName = source.internalName,
            url = source.pluginUrl,
            isOnline = true,
            filePath = file.absolutePath,
            version = PLUGIN_VERSION_NOT_SET
        )
        try {
        tempFile.outputStream().use { writeStream ->
            val downloadResponse =
                app.get(convertRawGitUrl(upgradeToHttps(source.pluginUrl)))
            if (downloadResponse.code !in 200..299) {
                downloadResponse.body.close()
                throw ErrorLoadingException(
                    "Plugin download failed: HTTP ${downloadResponse.code}"
                )
            }
            downloadResponse.body.use { body ->
                val readStream = body.byteStream()
                ApkUpdater.transfer(
                    writeStream = writeStream,
                    readStream = readStream,
                    length = source.size,
                    downloadProgress = downloadProgress,
                    digest = source.digest
                )
            }
        }

        // Always load the plugin
        unloadPlugin(file.absolutePath)

        // Audit-6 #9: move the installed file aside instead of
        // deleting it — it is only discarded once the replacement
        // has proven it loads (see the rollback at loadPlugin
        // below). The old flow deleted the working file here, so
        // an update whose digest matched but whose dex/manifest
        // this build cannot load destroyed the working plugin
        // permanently.
        if (backupFile != null && file.exists()) {
            Files.move(
                file.toPath(),
                backupFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        } else {
            file.delete() // delete if we somehow already have this downloaded?
        }
        file.parentFile?.mkdirs() // make the directories as Files.move needs this to work

        // Audit-7 #49: a plain IOException from this move (disk
        // error, cross-device fallback failing) used to escape
        // with the working file parked as .bak — a name no code
        // ever reads — and the plugin simply gone. Roll back
        // like a load failure does.
        try {
            try {
                Files.move(
                    tempFile.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tempFile.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        } catch (e: Exception) {
            rollbackPluginUpdate(file, backupFile, previousAnchor, context, pluginData)
            throw e
        }
        tempMoved = true
        } finally {
            // Audit-4 #32: see tempMoved above.
            if (!tempMoved) tempFile.delete()
        }

        // Audit-3 #1: anchor BEFORE load, like the legacy path
        // (PluginManager.downloadPlugin). Storing after load made
        // loadPlugin compare the new file against the previous
        // version's anchor, so every update via this screen failed
        // with "Unable to load plugin" and stayed broken.
        //
        // Audit-9 #2: when the manifest carries no usable SHA-256
        // digest, CLEAR any previous anchor instead of leaving it
        // — the stale anchor made loadPlugin refuse the new file
        // forever and rolled every update back (the Audit-7 #6
        // bug, which was only ever fixed on the legacy path).
        if (anchorHash != null) {
            PluginManager.storePluginHash(file.absolutePath, anchorHash)
        } else {
            PluginManager.removePluginHash(file.absolutePath)
        }

        val result = try {
            PluginManager.loadPluginLocked(
                context = context,
                file = file,
                data = pluginData
            )
        } catch (e: Exception) {
            rollbackPluginUpdate(file, backupFile, previousAnchor, context, pluginData)
            throw e
        }
        if (!result) {
            // Audit-6 #9: the replacement cannot load — put the
            // working file and its anchor back before reporting
            // the failure, instead of leaving the broken file in
            // place to fail at every startup with the plugin gone.
            rollbackPluginUpdate(file, backupFile, previousAnchor, context, pluginData)
            throw ErrorLoadingException("Unable to load plugin ${source.internalName}")
        }
        backupFile?.delete()

        return@withContext file.absolutePath
    }

    override fun getLocalPlugins(localUuid: Uuid): List<Plugin> {
        val plugins = PluginManager.getPluginsLocal()
        return plugins.map { plugin ->
            Plugin(
                info = PluginInfo(
                    name = plugin.internalName,
                    internalName = plugin.internalName,
                    version = plugin.version,
                    tvTypes = persistentListOf(),
                    authors = persistentListOf(),
                    status = 1,
                    iconUrl = null,
                    language = null,
                    description = null,
                    repositoryUrl = null
                ),
                source = null,
                status = PluginStatus.Idle,
                downloadLocation = plugin.filePath,
                repository = localUuid,
            )
        }
    }

    override suspend fun deletePlugin(location: String) {
        deletePlugin(File(location))
    }

    override suspend fun deleteRepository(repository: RepositoryInfo) {
        val context = CommonActivity.activity ?: throw ErrorLoadingException("No activity found")
        removeRepository(
            context,
            repository.toData()
        )
    }

    override suspend fun updateRepositoryInfo(repository: RepositoryInfo) {
        addRepository(
            repository.toData()
        )
    }
}