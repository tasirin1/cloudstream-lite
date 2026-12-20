package com.lagradost.cloudstream3

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.util.AttributeSet
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.annotation.IdRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.cardview.widget.CardView
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.children
import androidx.core.view.get
import androidx.core.view.isGone
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.view.marginStart
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavOptions
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.ui.setupWithNavController
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.navigationrail.NavigationRailView
import com.google.android.material.snackbar.Snackbar
import com.jaredrummler.android.colorpicker.ColorPickerDialogListener
import com.lagradost.cloudstream3.APIHolder.allProviders
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.APIHolder.initAll
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity.loadThemes
import com.lagradost.cloudstream3.CommonActivity.onColorSelectedEvent
import com.lagradost.cloudstream3.CommonActivity.onDialogDismissedEvent
import com.lagradost.cloudstream3.CommonActivity.onUserLeaveHint
import com.lagradost.cloudstream3.CommonActivity.screenHeight
import com.lagradost.cloudstream3.CommonActivity.setActivityInstance
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.CommonActivity.updateLocale
import com.lagradost.cloudstream3.CommonActivity.updateTheme
import com.lagradost.cloudstream3.databinding.ActivityMainBinding
import com.lagradost.cloudstream3.databinding.ActivityMainTvBinding
import com.lagradost.cloudstream3.databinding.BottomResultviewPreviewBinding
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.mvvm.observe
import com.lagradost.cloudstream3.mvvm.observeNullable
import com.lagradost.cloudstream3.network.initClient
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.PluginManager.loadSinglePlugin
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.APP_STRING
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.APP_STRING_PLAYER
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.APP_STRING_REPO
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.APP_STRING_RESUME_WATCHING
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.APP_STRING_SEARCH
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.APP_STRING_SHARE
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.localListApi
import com.lagradost.cloudstream3.syncproviders.SyncAPI
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.SyncWatchType
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.account.AccountHelper.showAccountSelectLinear
import com.lagradost.cloudstream3.ui.download.DOWNLOAD_NAVIGATE_TO
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.ui.library.LibraryViewModel
import com.lagradost.cloudstream3.ui.player.BasicLink
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.LinkGenerator
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.ui.result.START_ACTION_RESUME_LATEST
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import com.lagradost.cloudstream3.ui.search.SearchFragment
import com.lagradost.cloudstream3.ui.search.SearchResultBuilder
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.animationsEnabled
import com.lagradost.cloudstream3.ui.settings.Globals.isLandscape
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.settings.Globals.updateTv
import com.lagradost.cloudstream3.ui.settings.SettingsGeneral
import com.lagradost.cloudstream3.ui.setup.HAS_DONE_SETUP_KEY
import com.lagradost.cloudstream3.ui.setup.SetupFragmentExtensions
import com.lagradost.cloudstream3.utils.AppContextUtils.getApiDubstatusSettings
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import com.lagradost.cloudstream3.utils.AppContextUtils.isNetworkAvailable
import com.lagradost.cloudstream3.utils.AppContextUtils.loadCache
import com.lagradost.cloudstream3.utils.AppContextUtils.loadRepository
import com.lagradost.cloudstream3.utils.AppContextUtils.loadResult
import com.lagradost.cloudstream3.utils.AppContextUtils.loadSearchResult
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import com.lagradost.cloudstream3.utils.AppContextUtils.updateHasTrailers
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.attachBackPressedCallback
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.detachBackPressedCallback
import com.lagradost.cloudstream3.utils.BackupUtils.backup
import com.lagradost.cloudstream3.utils.BackupUtils.setUpBackup
import com.lagradost.cloudstream3.utils.BiometricAuthenticator.BiometricCallback
import com.lagradost.cloudstream3.utils.BiometricAuthenticator.deviceHasPasswordPinLock
import com.lagradost.cloudstream3.utils.BiometricAuthenticator.isAuthEnabled
import com.lagradost.cloudstream3.utils.BiometricAuthenticator.startBiometricAuthentication
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.DataStore.setKey
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStoreHelper.accounts
import com.lagradost.cloudstream3.utils.DataStoreHelper.migrateResumeWatching
import com.lagradost.cloudstream3.utils.Event
import com.lagradost.cloudstream3.utils.ImageLoader.loadImage
import com.lagradost.cloudstream3.utils.SingleSelectionHelper.showBottomDialog
import com.lagradost.cloudstream3.utils.SnackbarHelper.showSnackbar
import com.lagradost.cloudstream3.utils.TvChannelUtils
import com.lagradost.cloudstream3.utils.UIHelper.changeStatusBarState
import com.lagradost.cloudstream3.utils.UIHelper.checkWrite
import com.lagradost.cloudstream3.utils.UIHelper.dismissSafe
import com.lagradost.cloudstream3.utils.UIHelper.enableEdgeToEdgeCompat
import com.lagradost.cloudstream3.utils.UIHelper.fixSystemBarsPadding
import com.lagradost.cloudstream3.utils.UIHelper.getResourceColor
import com.lagradost.cloudstream3.utils.UIHelper.hideKeyboard
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.UIHelper.requestRW
import com.lagradost.cloudstream3.utils.UIHelper.setNavigationBarColorCompat
import com.lagradost.cloudstream3.utils.UIHelper.showProgress
import com.lagradost.cloudstream3.utils.UIHelper.toPx
import com.lagradost.cloudstream3.utils.USER_PROVIDER_API
import com.lagradost.cloudstream3.utils.USER_SELECTED_HOMEPAGE_API
import com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager
import com.lagradost.cloudstream3.utils.setText
import com.lagradost.cloudstream3.utils.setTextHtml
import com.lagradost.cloudstream3.utils.txt
import com.lagradost.safefile.SafeFile
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.Charset
import kotlin.reflect.full.createInstance
import kotlin.system.exitProcess
import com.lagradost.cloudstream3.utils.InAppUpdater.runAutoUpdate

class MainActivity : AppCompatActivity(), ColorPickerDialogListener, BiometricCallback {
    companion object {
        var activityResultLauncher: ActivityResultLauncher<Intent>? = null

        const val TAG = "MAINACT"
        // Audit-23 #60: keys of custom-site clones added this
        // process, so reloads can remove deleted ones and
        // never stack duplicates.
        val customSiteCloneKeys = mutableSetOf<String>()
        var lastError: String? = null

        /** Update lastError variable based on error file, to check if app crashed.
         * Can be called multiple times without changing the lastError variable changing.
         **/
        fun setLastError(context: Context) {
            if (lastError != null) return

            val errorFile = context.filesDir.resolve("last_error")
            if (errorFile.exists() && errorFile.isFile) {
                lastError = errorFile.readText(Charset.defaultCharset())
                errorFile.delete()
            } else {
                lastError = null
            }
        }

        private const val FILE_DELETE_KEY = "FILES_TO_DELETE_KEY"
        const val API_NAME_EXTRA_KEY = "API_NAME_EXTRA_KEY"

        /**
         * Transient files to delete on application exit.
         * Deletes files on onDestroy().
         */
        private var filesToDelete: Set<String>
            // This needs to be persistent because the application may exit without calling onDestroy.
            get() = getKey<Set<String>>(FILE_DELETE_KEY) ?: setOf()
            private set(value) = setKey(FILE_DELETE_KEY, value)

        /**
         * Add file to delete on Exit.
         */
        fun deleteFileOnExit(file: File) {
            filesToDelete = filesToDelete + file.path
        }

        /**
         * Setting this will automatically enter the query in the search
         * next time the search fragment is opened.
         * This variable will clear itself after one use. Null does nothing.
         *
         * This is a very bad solution but I was unable to find a better one.
         **/
        var nextSearchQuery: String? = null

        /**
         * Fires every time a new batch of plugins have been loaded, no guarantee about how often this is run and on which thread
         * Boolean signifies if stuff should be force reloaded (true if force reload, false if reload when necessary).
         *
         * The force reloading are used for plugin development to instantly reload the page on deployWithAdb
         * */
        val afterPluginsLoadedEvent = Event<Boolean>()
        val mainPluginsLoadedEvent =
            Event<Boolean>() // homepage api, used to speed up time to load for homepage
        val afterRepositoryLoadedEvent = Event<Boolean>()

        // kinda shitty solution, but cant com main->home otherwise for popups
        val bookmarksUpdatedEvent = Event<Boolean>()

        /**
         * Used by DataStoreHelper to fully reload home when switching accounts
         */
        val reloadHomeEvent = Event<Boolean>()

        /**
         * Used by DataStoreHelper to fully reload library when switching accounts
         */
        val reloadLibraryEvent = Event<Boolean>()

        /**
         * Used by DataStoreHelper to fully reload Navigation Rail header picture
         */
        val reloadAccountEvent = Event<Boolean>()

        /**
         * @return true if the str has launched an app task (be it successful or not)
         * @param isWebview does not handle providers and opening download page if true. Can still add repos and login.
         * */
        fun handleAppIntentUrl(
            activity: FragmentActivity?,
            str: String?,
            isWebview: Boolean,
            extraArgs: Bundle? = null
        ): Boolean =
            with(activity) {
                // TODO MUCH BETTER HANDLING

                // Invalid URIs can crash
                fun safeURI(uri: String) = safe { URI(uri) }

                // Audit-25 #42: prefix matching accepted
                // lookalike hosts — https://example.com.evil
                // matched a provider whose mainUrl is
                // https://example.com, and https://cs.repo.evil
                // was taken for the repo deep link. Compare
                // scheme/host/port exactly and require a path
                // boundary after the base path.
                fun hostBoundaryMatch(candidate: String, base: String): Boolean {
                    val c = safeURI(candidate) ?: return false
                    val b = safeURI(base) ?: return false
                    val candidateHost = c.host
                    val baseHost = b.host
                    if (candidateHost == null || baseHost == null) {
                        val trimmedBase = base.trimEnd('/')
                        return candidate.startsWith(trimmedBase) &&
                            (candidate.length == trimmedBase.length ||
                                candidate[trimmedBase.length] in "/?#")
                    }
                    if (!c.scheme.equals(b.scheme, ignoreCase = true)) return false
                    if (!candidateHost.equals(baseHost, ignoreCase = true)) return false
                    if (c.port != b.port) return false
                    val basePath = (b.path ?: "").trimEnd('/')
                    if (basePath.isEmpty()) return true
                    val candidatePath = c.path ?: ""
                    return candidatePath == basePath ||
                        candidatePath.startsWith("$basePath/")
                }

                // Audit-27: browsable deep links can be fired by
                // any app/web page. Repository fetch, player and
                // local-plugin reload therefore confirm FIRST
                // (loadRepository used to fetch the repo JSON
                // before its add-dialog ever showed).
                fun confirmExternal(message: String, action: () -> Unit): Boolean {
                    val act = activity ?: return false
                    if (act.isFinishing || act.isDestroyed) return false
                    AlertDialog.Builder(act)
                        .setMessage(message)
                        .setPositiveButton(android.R.string.ok) { _, _ -> action() }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                    return true
                }
                fun isHttpsWithHost(candidate: String): Boolean {
                    val u = safeURI(candidate) ?: return false
                    return u.scheme.equals("https", ignoreCase = true) &&
                        !u.host.isNullOrBlank()
                }

                if (str != null && this != null) {
                    if (safeURI(str)?.scheme.equals("https", ignoreCase = true) &&
                        safeURI(str)?.host.equals("cs.repo", ignoreCase = true) &&
                        str.contains("?")
                    ) {
                        val realUrl = "https://" + str.substringAfter("?")
                        if (!isHttpsWithHost(realUrl)) return false
                        return confirmExternal(
                            getString(R.string.confirm_fetch_repository, realUrl)
                        ) { loadRepository(realUrl) }
                    } else if (safeURI(str)?.scheme == APP_STRING) {
                        // This specific intent is used for the gradle deployWithAdb
                        // https://github.com/recloudstream/gradle/blob/master/src/main/kotlin/com/lagradost/cloudstream3/gradle/tasks/DeployWithAdbTask.kt#L46
                        if (str == "$APP_STRING:") {
                            return confirmExternal(
                                getString(R.string.confirm_reload_local_plugins)
                            ) {
                                ioSafe {
                                    PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_hotReloadAllLocalPlugins(
                                        activity
                                    )
                                }
                            }
                        }
                    } else if (safeURI(str)?.scheme == APP_STRING_REPO) {
                        val url = str.replaceFirst(APP_STRING_REPO, "https")
                        if (!isHttpsWithHost(url)) return false
                        return confirmExternal(
                            getString(R.string.confirm_fetch_repository, url)
                        ) { loadRepository(url) }
                    } else if (safeURI(str)?.scheme == APP_STRING_SEARCH) {
                        val query = str.substringAfter("$APP_STRING_SEARCH://")
                        nextSearchQuery =
                            try {
                                URLDecoder.decode(query, "UTF-8")
                            } catch (t: Throwable) {
                                logError(t)
                                query
                            }
                        // Use both navigation views to support both layouts.
                        // It might be better to use the QuickSearch.
                        activity?.findViewById<BottomNavigationView>(R.id.nav_view)?.selectedItemId =
                            R.id.navigation_search
                        activity?.findViewById<NavigationRailView>(R.id.nav_rail_view)?.selectedItemId =
                            R.id.navigation_search
                    } else if (safeURI(str)?.scheme == APP_STRING_PLAYER) {
                        val uri = str.toUri()
                        val name = uri.getQueryParameter("name")
                        // Audit-10 #19: an opaque
                        // "cloudstreamplayer:foo" link (no //)
                        // has a null authority — decoding it
                        // threw an NPE and crashed the app.
                        val authority = uri.authority ?: return false
                        // Audit-23 #57: Uri.authority is already
                        // decoded; decoding again corrupted
                        // %-escapes in the real URL and a stray
                        // % threw out of the deep-link handler.
                        // Audit-24 #39: "httpevil" is not http;
                        // URLDecoder also turns + into space,
                        // so only decode %-escapes.
                        val url = if (authority.startsWith("http://", true) ||
                            authority.startsWith("https://", true)
                        ) {
                            authority
                        } else {
                            try {
                                URLDecoder.decode(
                                    authority.replace("+", "%2B"), "UTF-8"
                                )
                            } catch (_: Throwable) {
                                authority
                            }
                        }

                        // Audit-27: only http(s)/magnet targets,
                        // confirmed with the host shown — a
                        // browsable link must not silently start
                        // playback (extract=true) of any scheme.
                        val target = safeURI(url)
                        val scheme = target?.scheme?.lowercase()
                        val label = when {
                            scheme == "magnet" -> "magnet:…"
                            (scheme == "http" || scheme == "https") &&
                                !target?.host.isNullOrBlank() ->
                                "$scheme://${target?.host}/…"
                            else -> return false
                        }
                        return confirmExternal(
                            getString(R.string.confirm_play_external_link, label)
                        ) {
                            navigate(
                                R.id.global_to_navigation_player,
                                GeneratorPlayer.newInstance(
                                    LinkGenerator(
                                        listOf(BasicLink(url, name)),
                                        extract = true,
                                        id = url.hashCode()
                                    ), 0
                                )
                            )
                        }
                    } else if (safeURI(str)?.scheme == APP_STRING_RESUME_WATCHING) {
                        val id =
                            str.substringAfter("$APP_STRING_RESUME_WATCHING://").toIntOrNull()
                                ?: return false
                        // Audit-28 #7: a browsable link must not
                        // silently resume playback. Validate the
                        // id against the stored continue-watching
                        // cards first, then confirm with the
                        // title shown before anything plays.
                        ioSafe {
                            val resumeWatchingCard =
                                HomeViewModel.getResumeWatching()?.firstOrNull { it.id == id }
                                    ?: return@ioSafe
                            activity?.runOnUiThread {
                                confirmExternal(
                                    getString(
                                        R.string.confirm_resume_watching,
                                        resumeWatchingCard.name.take(120)
                                    )
                                ) {
                                    activity.loadSearchResult(
                                        resumeWatchingCard,
                                        START_ACTION_RESUME_LATEST
                                    )
                                }
                            }
                        }
                        return true
                    } else if (safeURI(str)?.scheme == APP_STRING_SHARE) {
                        // Audit-28 #7: csshare carries an
                        // attacker-chosen provider + data URL and
                        // used to load it with no confirmation or
                        // validation (parts[1] also crashed into
                        // the catch on a malformed link). Require
                        // exactly two bounded parts, a provider
                        // that is actually installed, and confirm
                        // with both shown before loading.
                        val decoded = try {
                            val data = str.substringAfter("$APP_STRING_SHARE:")
                            val parts = data.split("?")
                            if (parts.size != 2) return false
                            val apiName =
                                String(base64DecodeArray(parts[0]), Charsets.UTF_8).trim()
                            val url =
                                String(base64DecodeArray(parts[1]), Charsets.UTF_8).trim()
                            if (apiName.isBlank() || apiName.length > 128 ||
                                url.isBlank() || url.length > 8192 ||
                                url.any { it.isISOControl() }
                            ) return false
                            // Reject an unknown provider only once
                            // plugins are fully loaded: on a cold
                            // start (e.g. a TV-channel csshare) the
                            // provider may simply not be registered
                            // yet, and the confirmation above is
                            // what guards the load either way.
                            if (PluginManager.deferredPluginsLoaded &&
                                apis.none { it.name == apiName }
                            ) return false
                            apiName to url
                        } catch (e: Exception) {
                            showToast("Invalid Uri", Toast.LENGTH_SHORT)
                            return false
                        }
                        val (apiName, url) = decoded
                        return confirmExternal(
                            getString(
                                R.string.confirm_open_shared_link,
                                apiName,
                                url.take(200)
                            )
                        ) {
                            loadResult(url, apiName, "")
                        }
                    } else if (!isWebview) {
                        if (str == DOWNLOAD_NAVIGATE_TO ||
                            str.startsWith("$DOWNLOAD_NAVIGATE_TO/")
                        ) {
                            this.navigate(R.id.navigation_downloads)
                            return true
                        } else {
                            val apiName = extraArgs?.getString(API_NAME_EXTRA_KEY)
                                ?.takeIf { it.isNotBlank() }
                            // if provided, try to match the api name instead of the api url
                            // this is in order to also support providers that use JSON dataUrls
                            // for example
                            if (apiName != null) {
                                loadResult(str, apiName, "")
                                return true
                            }

                            val matchedApi = apis.filter {
                                hostBoundaryMatch(str, it.mainUrl)
                            }.firstOrNull()
                            if (matchedApi != null) {
                                loadResult(str, matchedApi.name, "")
                                return true
                            }
                        }
                    }
                }
                return false
            }


        fun centerView(view: View?) {
            if (view == null) return
            try {
                    val r = Rect(0, 0, 0, 0)
                view.getDrawingRect(r)
                val x = r.centerX()
                val y = r.centerY()
                val dx = r.width() / 2 //screenWidth / 2
                val dy = screenHeight / 2
                val r2 = Rect(x - dx, y - dy, x + dx, y + dy)
                view.requestRectangleOnScreen(r2, false)
            } catch (_: Throwable) {
            }
        }
    }


    var lastPopup: SearchResponse? = null
    var lastPopupJob: Job? = null
    fun loadPopup(result: SearchResponse, load: Boolean = true) {
        lastPopup = result
        val syncName = syncViewModel.syncName(result.apiName)

        // based on apiName we decide on if it is a local list or not, this is because
        // we want to show a bit of extra UI to sync apis
        if (result is SyncAPI.LibraryItem && syncName != null) {
            isLocalList = false
            syncViewModel.setSync(syncName, result.syncId)
            syncViewModel.updateMetaAndUser()
        } else {
            isLocalList = true
            syncViewModel.clear()
        }

        lastPopupJob?.cancel()
        lastPopupJob = if (load) {
            viewModel.load(
                this, result.url, result.apiName, false, if (getApiDubstatusSettings()
                        .contains(DubStatus.Dubbed)
                ) DubStatus.Dubbed else DubStatus.Subbed, null
            )
        } else {
            viewModel.loadSmall(result)
        }
    }

    override fun onColorSelected(dialogId: Int, color: Int) {
        onColorSelectedEvent.invoke(Pair(dialogId, color))
    }

    override fun onDialogDismissed(dialogId: Int) {
        onDialogDismissedEvent.invoke(dialogId)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateLocale() // android fucks me by chaining lang when rotating the phone
        updateTheme(this) // Update if system theme

        // Fork fix: safe cast, same masking problem as in onCreate.
        val navHostFragment =
            supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as? NavHostFragment
                ?: return
        navHostFragment.navController.currentDestination?.let { updateNavBar(it) }
    }

    private fun updateNavBar(destination: NavDestination) {
        this.hideKeyboard()

        val isNavVisible = listOf(
            R.id.navigation_home,
            R.id.navigation_search,
            R.id.navigation_library,
            R.id.navigation_downloads,
            R.id.navigation_settings,
            R.id.navigation_download_child,
            R.id.navigation_download_queue,
            R.id.navigation_subtitles,
            R.id.navigation_settings_player,
            R.id.navigation_settings_updates,
            R.id.navigation_settings_ui,
            R.id.navigation_settings_account,
            R.id.navigation_settings_providers,
            R.id.navigation_settings_general,
            R.id.navigation_settings_extensions,
            R.id.navigation_settings_plugins,
        ).contains(destination.id)


        

        binding?.apply {
            navRailView.isVisible = isNavVisible && isLandscape()
            navView.isVisible = isNavVisible && !isLandscape()
            navHostFragment.apply {
                val marginPx = resources.getDimensionPixelSize(R.dimen.nav_rail_view_width)
                layoutParams =
                    (navHostFragment.layoutParams as ViewGroup.MarginLayoutParams).apply {
                        marginStart =
                            if (isNavVisible && isLandscape() && isLayout(TV or EMULATOR)) marginPx else 0
                    }
            }

            /**
             * We need to make sure if we return to a sub-fragment,
             * the correct navigation item is selected so that it does not
             * highlight the wrong one in UI.
             */
            when (destination.id) {
                in listOf(
                    R.id.navigation_downloads,
                    R.id.navigation_download_child,
                    R.id.navigation_download_queue
                ) -> {
                    navRailView.menu.findItem(R.id.navigation_downloads).isChecked = true
                    navView.menu.findItem(R.id.navigation_downloads).isChecked = true
                }

                in listOf(
                    R.id.navigation_settings,
                    R.id.navigation_subtitles,
                    R.id.navigation_settings_player,
                    R.id.navigation_settings_updates,
                    R.id.navigation_settings_ui,
                    R.id.navigation_settings_account,
                    R.id.navigation_settings_providers,
                    R.id.navigation_settings_general,
                    R.id.navigation_settings_extensions,
                    R.id.navigation_settings_plugins,
                ) -> {
                    navRailView.menu.findItem(R.id.navigation_settings).isChecked = true
                    navView.menu.findItem(R.id.navigation_settings).isChecked = true
                }
            }
        }
    }

    // Audit-27: one stable observer instance, registered once
    // in onCreate and removed in onDestroy. Re-adding a bound
    // method reference on every onResume relied on callable-
    // reference equality for Event's set dedup, and the
    // registration outlived onPause with no pairing.
    private val pluginsLoadedObserver: (Boolean) -> Unit = { success ->
        onAllPluginsLoaded(success)
    }

    override fun onResume() {
        super.onResume()
        setActivityInstance(this)
        // Audit-27 #11: returning from device-lock settings.
        if (biometricAwaitingDeviceLock) {
            biometricAwaitingDeviceLock = false
            if (deviceHasPasswordPinLock(this)) {
                startBiometricAuthentication(
                    this, R.string.biometric_authentication_title, false
                )
            } else {
                onAuthenticationError()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        // Audit-5 #33: the delayed-installer hook that used to
        // live here was removed with the dead PackageInstaller
        // chain (PackageInstallerService + ApkInstaller) — nothing
        // could ever start that service since InAppUpdater was
        // made inert, so delayedInstaller was always null.
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        CommonActivity.dispatchKeyEvent(this, event) ?: super.dispatchKeyEvent(event)

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean =
        CommonActivity.onKeyDown(this, keyCode, event) ?: super.onKeyDown(keyCode, event)


    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        onUserLeaveHint(this)
    }

    @SuppressLint("ApplySharedPref") // commit since the op needs to be synchronous
    private fun showConfirmExitDialog(settingsManager: SharedPreferences) {
        val confirmBeforeExit = settingsManager.getInt(getString(R.string.confirm_exit_key), -1)

        if (confirmBeforeExit == 1 || (confirmBeforeExit == -1 && isLayout(PHONE))) {
            // finish() causes a bug on some TVs where player
            // may keep playing after closing the app.
            if (isLayout(TV)) exitProcess(0) else finish()
            return
        }

        val dialogView = layoutInflater.inflate(R.layout.confirm_exit_dialog, null)
        val dontShowAgainCheck: CheckBox = dialogView.findViewById(R.id.checkboxDontShowAgain)
        val builder: AlertDialog.Builder = AlertDialog.Builder(this)
        builder.setView(dialogView)
            .setTitle(R.string.confirm_exit_dialog)
            .setNegativeButton(R.string.no) { _, _ -> /*NO-OP*/ }
            .setPositiveButton(R.string.yes) { _, _ ->
                if (dontShowAgainCheck.isChecked) {
                    settingsManager.edit(commit = true) {
                        putInt(getString(R.string.confirm_exit_key), 1)
                    }
                }
                // finish() causes a bug on some TVs where player
                // may keep playing after closing the app.
                if (isLayout(TV)) exitProcess(0) else finish()
            }

        builder.show().setDefaultFocus()
    }

    override fun onDestroy() {
        // Fork fix (audit #45): recursive deletes used to run on the
        // main thread during teardown; on slow storage (the STB
        // target) that visibly stalls activity recreation.
        val toDelete = filesToDelete
        filesToDelete = setOf()
        // Audit-27: the persisted path set was deleteRecursively()d
        // verbatim. deleteFileOnExit is reachable with arbitrary
        // files (SubtitleResource.addFile is plugin-facing) and
        // the set survives in preferences, so a registered or
        // tampered path like shared storage would be wiped
        // recursively on destroy. Only strict children of the
        // app's own cache/files dirs are deleted now (temp
        // subtitle files live in cacheDir); the roots themselves
        // and anything outside are refused.
        val safeRoots = listOfNotNull(
            cacheDir, filesDir, externalCacheDir, getExternalFilesDir(null)
        ).mapNotNull { safe { it.canonicalFile } }
        ioSafe {
            toDelete.forEach { path ->
                val target = safe { File(path).canonicalFile }
                val allowed = target != null && safeRoots.any { root ->
                    target.path.startsWith(root.path + File.separator)
                }
                if (!allowed) {
                    Log.w(TAG, "Refusing to delete non-temp path")
                    return@forEach
                }
                val result = target!!.deleteRecursively()
                Log.d(TAG, "Deleted temporary file: $result")
            }
        }
        // Fork fix (audit #47): the restart_service broadcast went to
        // VideoDownloadRestartReceiver, whose body was fully commented
        // out and which was disabled in the manifest; both are removed.
        // Fork fix (audit #46): the static launcher's callback captures
        // an Activity; drop the reference on destroy so a destroyed
        // activity is not retained until the next registration.
        activityResultLauncher = null
        afterPluginsLoadedEvent -= pluginsLoadedObserver
        detachBackPressedCallback("MainActivityDefault")
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Audit-26 #78: without setIntent, getIntent() kept
        // returning the ORIGINAL intent — recreation replayed
        // the stale deep link and lost the new one.
        setIntent(intent)
        handleAppIntent(intent)
    }

    private fun handleAppIntent(intent: Intent?) {
        if (intent == null) return
        if (biometricPending && intent.data != null) {
            pendingDeepLinkIntent = Intent(intent)
            return
        }
        val str = intent.dataString
        loadCache()

        handleAppIntentUrl(this, str, false, intent.extras)
    }

    private fun NavDestination.matchDestination(@IdRes destId: Int): Boolean =
        hierarchy.any { it.id == destId }

    private var lastNavTime = 0L
    private fun onNavDestinationSelected(item: MenuItem, navController: NavController): Boolean {
        // Audit-25 #42: elapsedRealtime, not wall clock (a
        // clock change could debounce navigation for
        // minutes), and the window only starts on a tap
        // that actually navigates — tapping the current
        // destination or a failed navigate used to eat the
        // next real tap within 400ms.
        val currentTime = SystemClock.elapsedRealtime()
        if (currentTime - lastNavTime < 400) return false

        val destinationId = item.itemId

        // Check if we are already at the selected destination
        if (navController.currentDestination?.id == destinationId) return false

        // Make all nav buttons focus on this specific view when nextFocusRightId
        val targetView = when (destinationId) {
            // Please note that if R.id.navigation_home is readded, then it will only take affect when
            // navigation to home for the second time as onNavDestinationSelected will not get called
            // when first loading up the app

            // R.id.navigation_home -> R.id.home_preview_change_api
            R.id.navigation_search -> R.id.main_search
            R.id.navigation_library -> R.id.main_search
            R.id.navigation_downloads -> R.id.download_appbar
            else -> null
        }
        if (targetView != null && isLayout(TV or EMULATOR)) {
            val fromView = binding?.navRailView
            if (fromView != null) {
                fromView.nextFocusRightId = targetView

                for (focusView in arrayOf(
                    R.id.navigation_downloads,
                    R.id.navigation_home,
                    R.id.navigation_search,
                    R.id.navigation_library,
                    R.id.navigation_settings,
                )) {
                    fromView.findViewById<View?>(focusView)?.nextFocusRightId = targetView
                }
            }
        }

        val builder = NavOptions.Builder().setLaunchSingleTop(true).setRestoreState(true)
        // Perf2 #2: no full-screen scale/fade tab transition on TV/STB.
        if (animationsEnabled()) {
            builder.setEnterAnim(R.anim.enter_anim)
                .setExitAnim(R.anim.exit_anim)
                .setPopEnterAnim(R.anim.pop_enter)
                .setPopExitAnim(R.anim.pop_exit)
        }
        if (item.order and Menu.CATEGORY_SECONDARY == 0) {
            builder.setPopUpTo(
                navController.graph.findStartDestination().id,
                inclusive = false,
                saveState = true
            )
        }
        return try {
            navController.navigate(destinationId, null, builder.build())
            lastNavTime = currentTime
            navController.currentDestination?.matchDestination(destinationId) == true
        } catch (e: IllegalArgumentException) {
            Log.e("NavigationError", "Failed to navigate: ${e.message}")
            false
        }
    }

    private val pluginsLock = Mutex()
    private fun onAllPluginsLoaded(success: Boolean = false) {
        ioSafe {
            pluginsLock.withLock {
                allProviders.withLock {
                    // Load cloned sites after plugins have been loaded since clones depend on plugins.
                    try {
                        val customSites =
                            getKey<Array<SettingsGeneral.CustomSite>>(USER_PROVIDER_API)
                                ?.toList() ?: emptyList()
                        fun cloneKey(
                            parentClass: String?,
                            name: String,
                            lang: String,
                            url: String
                        ) = "$parentClass|$name|$lang|${url.trimEnd('/')}"
                        val wantedKeys = customSites.map {
                            cloneKey(it.parentClassName, it.name, it.lang, it.url)
                        }.toSet()
                        // Remove clones of deleted custom sites.
                        // Audit-24 #32: remove ONE instance per
                        // stale key — an original provider that
                        // coincidentally matches the clone key
                        // must survive.
                        val staleKeys = customSiteCloneKeys - wantedKeys
                        for (staleKey in staleKeys) {
                            val clone = allProviders.firstOrNull { provider ->
                                cloneKey(
                                    provider::class.simpleName,
                                    provider.name,
                                    provider.lang,
                                    provider.mainUrl
                                ) == staleKey
                            }
                            if (clone != null) allProviders.remove(clone)
                        }
                        customSiteCloneKeys.retainAll(wantedKeys)
                        // Audit-24 #39: prune keys whose clone
                        // vanished (plugin unload) so it can be
                        // recreated; one bad parent must not
                        // abort the remaining clones.
                        customSiteCloneKeys.retainAll(
                            allProviders.map { provider ->
                                cloneKey(
                                    provider::class.simpleName,
                                    provider.name,
                                    provider.lang,
                                    provider.mainUrl
                                )
                            }.toSet()
                        )
                        customSites.forEach { custom ->
                            val key = cloneKey(
                                custom.parentClassName,
                                custom.name,
                                custom.lang,
                                custom.url
                            )
                            if (key in customSiteCloneKeys) return@forEach
                            allProviders.firstOrNull {
                                it::class.simpleName == custom.parentClassName
                            }?.let { parent ->
                                try {
                                    allProviders.add(
                                        parent::class.createInstance().apply {
                                            name = custom.name
                                            lang = custom.lang
                                            mainUrl = custom.url.trimEnd('/')
                                            canBeOverridden = false
                                            sourcePlugin = parent.sourcePlugin
                                        }
                                    )
                                    customSiteCloneKeys.add(key)
                                } catch (e: Exception) {
                                    logError(e)
                                }
                            }
                        }
                        // it.hashCode() is not enough to make sure they are distinct
                        // Audit-11 #5: through the locked rebuild
                        // entry point instead of assigning the
                        // field directly.
                        APIHolder.resetApis(allProviders.distinctBy {
                            it.lang + it.name + it.mainUrl + it::class.qualifiedName
                        })
                    } catch (e: Exception) {
                        logError(e)
                    }
                }
            }
        }
    }

    lateinit var viewModel: ResultViewModel2
    lateinit var syncViewModel: SyncViewModel
    private var libraryViewModel: LibraryViewModel? = null

    /** kinda dirty, however it signals that we should use the watch status as sync or not*/
    var isLocalList: Boolean = false
    override fun onCreateView(name: String, context: Context, attrs: AttributeSet): View? {

        viewModel = ViewModelProvider(this)[ResultViewModel2::class.java]
        syncViewModel = ViewModelProvider(this)[SyncViewModel::class.java]

        return super.onCreateView(name, context, attrs)
    }

    private fun hidePreviewPopupDialog() {
        bottomPreviewPopup.dismissSafe(this)
        lastPopupJob?.cancel()
        lastPopupJob = null
        bottomPreviewPopup = null
        bottomPreviewBinding = null
    }

    private var bottomPreviewPopup: Dialog? = null
    private var bottomPreviewBinding: BottomResultviewPreviewBinding? = null
    private fun showPreviewPopupDialog(): BottomResultviewPreviewBinding {
        val ret = (bottomPreviewBinding ?: run {

            val builder: Dialog
            val layout: Int

            if (isLayout(PHONE)) {
                builder =
                    BottomSheetDialog(this)
                layout = R.layout.bottom_resultview_preview
            } else {
                builder =
                    Dialog(this, R.style.DialogHalfFullscreen)
                layout = R.layout.bottom_resultview_preview_tv
                // No way to do this in styles :(
                builder.window?.setGravity(Gravity.CENTER_VERTICAL or Gravity.END)
            }

            val root = layoutInflater.inflate(layout, null, false)
            val binding = BottomResultviewPreviewBinding.bind(root)

            bottomPreviewBinding = binding
            builder.setContentView(root)
            builder.setOnDismissListener {
                bottomPreviewPopup = null
                bottomPreviewBinding = null
                viewModel.clear()
            }
            builder.setCanceledOnTouchOutside(true)
            builder.show()
            bottomPreviewPopup = builder
            binding
        })

        return ret
    }

    var binding: ActivityMainBinding? = null

    // Audit-26 #76: deep links arriving while the biometric
    // lock is up (or bypassing account-select entirely) are
    // held until authentication succeeds.
    private var biometricPending = false
    private var pendingDeepLinkIntent: Intent? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        afterPluginsLoadedEvent += pluginsLoadedObserver
        app.initClient(this, ignoreSSL = false)
        @OptIn(UnsafeSSL::class)
        insecureApp.initClient(this, ignoreSSL = true)

        val settingsManager = PreferenceManager.getDefaultSharedPreferences(this)

        setLastError(this)

        val settingsForProvider = SettingsJson()
        settingsForProvider.enableAdult =
            settingsManager.getBoolean(getString(R.string.enable_nsfw_on_providers_key), false)

        MainAPI.settingsForProvider = settingsForProvider

        loadThemes(this)
        enableEdgeToEdgeCompat()
        setNavigationBarColorCompat(R.attr.primaryGrayBackground)
        updateLocale()
        super.onCreate(savedInstanceState)

        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        updateTv()

        // backup when we update the app, I don't trust myself to not boot lock users, might want to make this a setting?
        safe {
            val appVer = BuildConfig.VERSION_NAME
            val lastAppAutoBackup: String = getKey<String>("VERSION_NAME") ?: ""
            if (appVer != lastAppAutoBackup) {
                setKey("VERSION_NAME", BuildConfig.VERSION_NAME)
                if (lastAppAutoBackup.isEmpty()) return@safe

                safe {
                    backup(this)
                }
                safe {
                    // Recompile oat on new version
                    PluginManager.deleteAllOatFiles(this)
                }
            }
        }

        // just in case, MAIN SHOULD *NEVER* BOOT LOOP CRASH
        // Fork fix: keep the inflate failure so a later startup failure can
        // report the real cause instead of a bare cast/null crash.
        var bindingInflateError: Throwable? = null
        binding = try {
            if (isLayout(TV or EMULATOR)) {
                val newLocalBinding = ActivityMainTvBinding.inflate(layoutInflater, null, false)
                setContentView(newLocalBinding.root)

                if (isLayout(TV)) {
                    // Put here any button you don't want focusing it to center the view
                    val exceptionButtons = listOf(
                        //R.id.home_preview_play_btt,
                        R.id.home_preview_info_btt,
                        R.id.home_preview_hidden_next_focus,
                        R.id.home_preview_hidden_prev_focus,
                        R.id.result_play_movie_button,
                        R.id.result_play_series_button,
                        R.id.result_resume_series_button,
                        R.id.result_play_trailer_button,
                        R.id.result_bookmark_Button,
                        R.id.result_favorite_Button,
                        R.id.result_search_Button,
                        R.id.result_episodes_show_button,
                    )

                    newLocalBinding.root.viewTreeObserver.addOnGlobalFocusChangeListener { _, newFocus ->
                        if (exceptionButtons.contains(newFocus?.id)) return@addOnGlobalFocusChangeListener
                        centerView(newFocus)
                    }
                }

                ActivityMainBinding.bind(newLocalBinding.root) // this may crash
            } else {
                val newLocalBinding = ActivityMainBinding.inflate(layoutInflater, null, false)
                setContentView(newLocalBinding.root)
                newLocalBinding
            }
        } catch (t: Throwable) {
            bindingInflateError = t
            showToast(txt(R.string.unable_to_inflate, t.message ?: ""), Toast.LENGTH_LONG)
            null
        }

        binding?.apply {
            fixSystemBarsPadding(
                navView,
                heightResId = R.dimen.nav_view_height,
                padTop = false,
                overlayCutout = false
            )

            fixSystemBarsPadding(
                navRailView,
                widthResId = R.dimen.nav_rail_view_width,
                padRight = false,
                padTop = false
            )

        }

        // overscan
        val padding = settingsManager.getInt(getString(R.string.overscan_key), 0).toPx
        binding?.homeRoot?.setPadding(padding, padding, padding, padding)

        changeStatusBarState(isLayout(EMULATOR))

        /** Biometric stuff for users without accounts **/
        val noAccounts = settingsManager.getBoolean(
            getString(R.string.skip_startup_account_select_key),
            false
        ) || accounts.count() <= 1

        if (isLayout(PHONE) && isAuthEnabled(this) &&
            (noAccounts || intent?.data != null)
        ) {
            biometricPending = true
            // Audit-26 #59: hide + authenticate unconditionally;
            // no device lock now errors out (finish) instead of
            // silently skipping the lock.
            binding?.navHostFragment?.isInvisible = true
            startBiometricAuthentication(this, R.string.biometric_authentication_title, false)
        }

        // Automatically enable jsdelivr if cant connect to raw.githubusercontent.com
        if (this.getKey<Boolean>(getString(R.string.jsdelivr_proxy_key)) == null && isNetworkAvailable()) {
            main {
                if (checkGithubConnectivity()) {
                    this.setKey(getString(R.string.jsdelivr_proxy_key), false)
                } else {
                    this.setKey(getString(R.string.jsdelivr_proxy_key), true)
                    showSnackbar(
                        this@MainActivity,
                        R.string.jsdelivr_enabled,
                        Snackbar.LENGTH_LONG,
                        R.string.revert
                    ) { setKey(getString(R.string.jsdelivr_proxy_key), false) }
                }
            }
        }

        ioSafe { SafeFile.check(this@MainActivity) }

        if (PluginManager.checkSafeModeFile()) {
            safe {
                showToast(R.string.safe_mode_file, Toast.LENGTH_LONG)
            }
        } else if (lastError == null) {
            // Perf2 #1: do not load every plugin at startup.
            // Register the bulk load for first use (see the
            // destination listener below); startup only loads
            // the home plugin and checks for plugin updates.
            PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_registerDeferredPluginLoad(this)
            ioSafe {
                DataStoreHelper.currentHomePage?.let { homeApi ->
                    mainPluginsLoadedEvent.invoke(loadSinglePlugin(this@MainActivity, homeApi))
                } ?: run {
                    mainPluginsLoadedEvent.invoke(false)
                }

                // The update check still runs at startup; only
                // outdated plugins get downloaded and loaded.
                if (settingsManager.getBoolean(
                        getString(R.string.auto_update_plugins_key),
                        true
                    )
                ) {
                    ioSafe {
                        PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_updateAllOnlinePluginsAndLoadThem(
                            this@MainActivity,
                            loadAllFirst = false
                        )
                    }
                }
            }
        } else {
            val builder: AlertDialog.Builder = AlertDialog.Builder(this)
            // Audit-24 #32: Back/outside-touch dismissed this
            // with no way back — plugins stayed unloaded and
            // the dialog never returned. Ok is the only exit.
            builder.setCancelable(false)
            builder.setTitle(R.string.safe_mode_title)
            builder.setMessage(R.string.safe_mode_description)
            builder.apply {
                setPositiveButton(R.string.safe_mode_crash_info) { _, _ ->
                    val tbBuilder: AlertDialog.Builder = AlertDialog.Builder(context)
                    tbBuilder.setTitle(R.string.safe_mode_title)
                    tbBuilder.setMessage(lastError)
                    tbBuilder.show()
                }

                // Audit-23 #35: lastError is process-static and
                // was never cleared, so every activity recreate
                // re-showed this dialog and plugins stayed
                // unloaded until force-stop. Ok is the user's
                // explicit exit from safe mode: clear it and
                // recreate so the normal plugin load runs.
                setNegativeButton("Ok") { _, _ ->
                    lastError = null
                    recreate()
                }
            }
            val dialog = builder.show()
            dialog.setDefaultFocus()
            // Crash info must not dismiss the safe-mode dialog.
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val tbBuilder: AlertDialog.Builder = AlertDialog.Builder(this@MainActivity)
                tbBuilder.setTitle(R.string.safe_mode_title)
                tbBuilder.setMessage(lastError)
                tbBuilder.show()
            }
        }


        fun setUserData(status: Resource<SyncAPI.AbstractSyncStatus>?) {
            if (isLocalList) return
            bottomPreviewBinding?.apply {
                when (status) {
                    is Resource.Success -> {
                        resultviewPreviewBookmark.isEnabled = true
                        resultviewPreviewBookmark.setText(status.value.status.stringRes)
                        resultviewPreviewBookmark.setIconResource(status.value.status.iconRes)
                    }

                    is Resource.Failure -> {
                        resultviewPreviewBookmark.isEnabled = false
                        resultviewPreviewBookmark.setIconResource(R.drawable.ic_baseline_bookmark_border_24)
                        resultviewPreviewBookmark.text = status.errorString
                    }

                    else -> {
                        resultviewPreviewBookmark.isEnabled = false
                        resultviewPreviewBookmark.showProgress()
                        //resultviewPreviewBookmark.setIconResource(R.drawable.ic_baseline_bookmark_border_24)
                        //resultviewPreviewBookmark.setText(R.string.loading)
                    }
                }
            }
        }

        fun setWatchStatus(state: WatchType?) {
            if (!isLocalList || state == null) return

            bottomPreviewBinding?.resultviewPreviewBookmark?.apply {
                setIconResource(state.iconRes)
                setText(state.stringRes)
            }
        }

        observe(viewModel.watchStatus, ::setWatchStatus)
        observe(syncViewModel.userData, ::setUserData)

        observeNullable(viewModel.page) { resource ->
            if (resource == null) {
                hidePreviewPopupDialog()
                return@observeNullable
            }
            when (resource) {
                is Resource.Failure -> {
                    showToast(R.string.error)
                    viewModel.clear()
                    hidePreviewPopupDialog()
                }

                is Resource.Loading -> {
                    showPreviewPopupDialog().apply {
                        resultviewPreviewLoading.isVisible = true
                        resultviewPreviewResult.isVisible = false
                        if (animationsEnabled()) resultviewPreviewLoadingShimmer.startShimmer() else resultviewPreviewLoadingShimmer.stopShimmer()
                    }
                }

                is Resource.Success -> {
                    val d = resource.value
                    showPreviewPopupDialog().apply {
                        resultviewPreviewLoading.isVisible = false
                        resultviewPreviewResult.isVisible = true
                        resultviewPreviewLoadingShimmer.stopShimmer()

                        resultviewPreviewTitle.text = d.title

                        resultviewPreviewMetaType.setText(d.typeText)
                        resultviewPreviewMetaYear.setText(d.yearText)
                        resultviewPreviewMetaDuration.setText(d.durationText)
                        resultviewPreviewMetaRating.setText(d.ratingText)

                        resultviewPreviewDescription.setTextHtml(d.plotText)
                        if (isLayout(PHONE)) {
                            resultviewPreviewPoster.loadImage(
                                d.posterImage ?: d.posterBackgroundImage,
                                headers = d.posterHeaders
                            )
                        } else {
                            resultviewPreviewPoster.loadImage(
                                d.posterBackgroundImage ?: d.posterImage,
                                headers = d.posterHeaders
                            )
                        }

                        setUserData(syncViewModel.userData.value)
                        setWatchStatus(viewModel.watchStatus.value)

                        resultviewPreviewBookmark.setOnClickListener {
                            //viewModel.updateWatchStatus(WatchType.PLANTOWATCH)
                            if (isLocalList) {
                                val value = viewModel.watchStatus.value ?: WatchType.NONE

                                this@MainActivity.showBottomDialog(
                                    WatchType.entries.map { getString(it.stringRes) }.toList(),
                                    value.ordinal,
                                    this@MainActivity.getString(R.string.action_add_to_bookmarks),
                                    showApply = false,
                                    {}) {
                                    viewModel.updateWatchStatus(
                                        WatchType.entries[it],
                                        this@MainActivity
                                    )
                                }
                            } else {
                                val value =
                                    (syncViewModel.userData.value as? Resource.Success)?.value?.status
                                        ?: SyncWatchType.NONE

                                this@MainActivity.showBottomDialog(
                                    SyncWatchType.entries.map { getString(it.stringRes) }.toList(),
                                    value.ordinal,
                                    this@MainActivity.getString(R.string.action_add_to_bookmarks),
                                    showApply = false,
                                    {}) {
                                    syncViewModel.setStatus(SyncWatchType.entries[it].internalId)
                                    syncViewModel.publishUserData()
                                }
                            }
                        }

                        observeNullable(viewModel.favoriteStatus) observeFavoriteStatus@{ isFavorite ->
                            resultviewPreviewFavorite.isVisible = isFavorite != null
                            if (isFavorite == null) return@observeFavoriteStatus

                            val drawable = if (isFavorite) {
                                R.drawable.ic_baseline_favorite_24
                            } else {
                                R.drawable.ic_baseline_favorite_border_24
                            }

                            resultviewPreviewFavorite.setImageResource(drawable)
                        }

                        resultviewPreviewFavorite.setOnClickListener {
                            viewModel.toggleFavoriteStatus(this@MainActivity) { newStatus: Boolean? ->
                                if (newStatus == null) return@toggleFavoriteStatus

                                val message = if (newStatus) {
                                    R.string.favorite_added
                                } else {
                                    R.string.favorite_removed
                                }

                                val name = (viewModel.page.value as? Resource.Success)?.value?.title
                                    ?: txt(R.string.no_data).asStringNull(this@MainActivity) ?: ""
                                showToast(txt(message, name), Toast.LENGTH_SHORT)
                            }
                        }

                        if (isLayout(PHONE)) // dont want this clickable on tv layout
                            resultviewPreviewDescription.setOnClickListener { view ->
                                view.context?.let { ctx ->
                                    val builder: AlertDialog.Builder =
                                        AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
                                    builder.setMessage(d.plotText.asString(ctx).html())
                                        .setTitle(d.plotHeaderText.asString(ctx))
                                        .show()
                                }
                            }

                        resultviewPreviewMoreInfo.setOnClickListener {
                            viewModel.clear()
                            hidePreviewPopupDialog()
                            lastPopup?.let {
                                loadSearchResult(it)
                            }
                        }
                    }
                }
            }
        }


        // init accounts
        ioSafe {
            // we need to run this after we init all apis, otherwise currentSyncApi will fuck itself
            this@MainActivity.runOnUiThread {
                // Change library icon with logo of current api in sync
                libraryViewModel =
                    ViewModelProvider(this@MainActivity)[LibraryViewModel::class.java]
                libraryViewModel?.currentApiName?.observe(this@MainActivity) {
                    val syncAPI = libraryViewModel?.currentSyncApi
                    Log.i("SYNC_API", "${syncAPI?.name}, ${syncAPI?.idPrefix}")
                    val icon = if (syncAPI?.idPrefix == localListApi.idPrefix) {
                        R.drawable.library_icon_selector
                    } else {
                        syncAPI?.icon ?: R.drawable.library_icon_selector
                    }

                    binding?.apply {
                        navRailView.menu.findItem(R.id.navigation_library)?.setIcon(icon)
                        navView.menu.findItem(R.id.navigation_library)?.setIcon(icon)
                    }
                }
            }
        }

        SearchResultBuilder.updateCache(this)

        ioSafe {
            initAll()
            // No duplicates (which can happen by registerMainAPI)
            // Audit-11 #5: locked rebuild, see above.
            APIHolder.resetApis(allProviders.distinctBy { it })
        }

        //  val navView: BottomNavigationView = findViewById(R.id.nav_view)
        setUpBackup()

        CommonActivity.init(this)
        // Fork fix: this used to be a hard cast. When the layout inflate
        // above failed (binding == null), the NavHostFragment does not
        // exist and the cast crashed with an NPE/ClassCast that hid the
        // real inflate error (force close on open, e.g. on API 23 TV
        // boxes). Log the original error and close cleanly instead.
        val navHostFragment =
            supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as? NavHostFragment
        if (navHostFragment == null) {
            logError(
                bindingInflateError
                    ?: RuntimeException("NavHostFragment missing in MainActivity.onCreate")
            )
            showToast(
                txt(R.string.unable_to_inflate, bindingInflateError?.message ?: ""),
                Toast.LENGTH_LONG
            )
            finish()
            return
        }
        val navController = navHostFragment.navController

        navController.addOnDestinationChangedListener { _: NavController, navDestination: NavDestination, bundle: Bundle? ->
            // Intercept search and add a query
            updateNavBar(navDestination)
            if (navDestination.matchDestination(R.id.navigation_search) && !nextSearchQuery.isNullOrBlank()) {
                bundle?.apply {
                    this.putString(SearchFragment.SEARCH_QUERY, nextSearchQuery)
                }
            }

            // Perf2 #1: the first screen beyond home/setup
            // needs providers (search, library, result, player,
            // settings, downloads, ...), so load the deferred
            // plugins then. Idempotent and concurrent-safe.
            if (!navDestination.matchDestination(R.id.navigation_home) &&
                !navDestination.matchDestination(R.id.navigation_setup_language) &&
                !navDestination.matchDestination(R.id.navigation_setup_extensions) &&
                !navDestination.matchDestination(R.id.navigation_setup_provider_languages) &&
                !navDestination.matchDestination(R.id.navigation_setup_media) &&
                !navDestination.matchDestination(R.id.navigation_setup_layout)
            ) {
                PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_requestDeferredPluginsLoaded()
            }

            if (navDestination.matchDestination(R.id.navigation_home)) {
                attachBackPressedCallback("MainActivity") {
                    showConfirmExitDialog(settingsManager)
                }
            } else detachBackPressedCallback("MainActivity")
        }

        //val navController = findNavController(R.id.nav_host_fragment)

        

        val rippleColor = ColorStateList.valueOf(getResourceColor(R.attr.colorPrimary, 0.1f))

        binding?.navView?.apply {
            itemRippleColor = rippleColor
            itemActiveIndicatorColor = rippleColor
            setupWithNavController(navController)
            setOnItemSelectedListener { item ->
                onNavDestinationSelected(
                    item,
                    navController
                )
            }

        }

        binding?.navRailView?.apply {
            if (isLayout(PHONE)) {
                itemRippleColor = rippleColor
                itemActiveIndicatorColor = rippleColor
            } else {
                val rippleColor = ColorStateList.valueOf(getResourceColor(R.attr.textColor, 1.0f))
                val rippleColorTransparent =
                    ColorStateList.valueOf(getResourceColor(R.attr.textColor, 0.2f))
                itemSpacing = 12.toPx // expandedItemSpacing does not have an attr
                itemRippleColor = rippleColorTransparent
                itemActiveIndicatorColor = rippleColor
            }
            setupWithNavController(navController)
            /*if (isLayout(TV or EMULATOR)) {
                background?.alpha = 200
            } else {
                background?.alpha = 255
            }*/

            setOnItemSelectedListener { item ->
                onNavDestinationSelected(
                    item,
                    navController
                )
            }


            fun noFocus(view: View) {
                view.tag = view.context.getString(R.string.tv_no_focus_tag)
                (view as? ViewGroup)?.let {
                    for (child in it.children) {
                        noFocus(child)
                    }
                }
            }
            //noFocus(this)

            val navProfileRoot = findViewById<LinearLayout>(R.id.nav_footer_root)

            if (isLayout(TV or EMULATOR)) {
                val navProfilePic = findViewById<ImageView>(R.id.nav_footer_profile_pic)
                val navProfileCard = findViewById<CardView>(R.id.nav_footer_profile_card)

                navProfileCard?.setOnClickListener {
                    showAccountSelectLinear()
                }

                val homeViewModel =
                    ViewModelProvider(this@MainActivity)[HomeViewModel::class.java]

                observe(homeViewModel.currentAccount) { currentAccount ->
                    if (currentAccount != null) {
                        navProfilePic?.loadImage(
                            currentAccount.image
                        )
                        navProfileRoot.isVisible = true
                    } else {
                        navProfileRoot.isGone = true
                    }
                }
            } else {
                navProfileRoot.isGone = true
            }
        }

        val rail = binding?.navRailView
        if (rail != null) {
            binding?.navRailView?.labelVisibilityMode =
                NavigationRailView.LABEL_VISIBILITY_UNLABELED
            //val focus = mutableSetOf<Int>()

            var prevId: Int? = null
            var prevView: View? = null

            // The genius engineers at google did not actually 
            // write a nextFocus for the navrail
            rail.findViewById<View?>(R.id.navigation_settings)?.nextFocusDownId =
                R.id.nav_footer_profile_card
            for (id in arrayOf(
                R.id.navigation_home,
                R.id.navigation_search,
                R.id.navigation_library,
                R.id.navigation_downloads,
                R.id.navigation_settings
            )) {
                val view = rail.findViewById<View?>(id) ?: continue
                prevId?.let { view.nextFocusUpId = it }
                prevView?.nextFocusDownId = id

                prevView = view
                prevId = id
                // Uncomment for focus expand
                
            }
        }

        // Navigation button long click functionality to scroll to top
        for (view in listOf(binding?.navView, binding?.navRailView)) {
            view?.findViewById<View?>(R.id.navigation_home)?.setOnLongClickListener {
                val recycler = binding?.root?.findViewById<RecyclerView?>(R.id.home_master_recycler)
                recycler?.smoothScrollToPosition(0)
                return@setOnLongClickListener recycler != null
            }

            view?.findViewById<View?>(R.id.navigation_library)?.setOnLongClickListener {
                val viewPager = binding?.root?.findViewById<ViewPager2?>(R.id.viewpager)
                    ?: return@setOnLongClickListener false
                try {
                    val children = (viewPager[0] as? RecyclerView)?.children
                        ?: return@setOnLongClickListener false
                    for (child in children) {
                        child.findViewById<RecyclerView?>(R.id.page_recyclerview)
                            ?.smoothScrollToPosition(0)
                    }
                } catch (_: IndexOutOfBoundsException) {
                } catch (t: Throwable) {
                    logError(t)
                }
                return@setOnLongClickListener true
            }

            view?.findViewById<View?>(R.id.navigation_search)?.setOnLongClickListener {
                for (recyclerId in arrayOf(
                    R.id.search_master_recycler,
                    R.id.search_autofit_results,
                    R.id.search_history_recycler
                )) {
                    val recycler = binding?.root?.findViewById<RecyclerView?>(recyclerId)
                        ?: return@setOnLongClickListener false
                    recycler.smoothScrollToPosition(0)
                }
                return@setOnLongClickListener true
            }

            view?.findViewById<View?>(R.id.navigation_downloads)?.setOnLongClickListener {
                val recycler: RecyclerView? = binding?.root?.findViewById(R.id.download_list)
                    ?: binding?.root?.findViewById(R.id.download_child_list)
                recycler?.smoothScrollToPosition(0)
                return@setOnLongClickListener recycler != null
            }
        }

        loadCache()
        updateHasTrailers()
        


        if (!checkWrite()) {
            requestRW()
            if (checkWrite()) return
        }

        // THIS IS CURRENTLY REMOVED BECAUSE HIGHER VERS OF ANDROID NEEDS A NOTIFICATION
        //if (!VideoDownloadManager.isMyServiceRunning(this, VideoDownloadKeepAliveService::class.java)) {
        //    val mYourService = VideoDownloadKeepAliveService()
        //    val mServiceIntent = Intent(this, mYourService::class.java).putExtra(START_VALUE_KEY, RESTART_ALL_DOWNLOADS_AND_QUEUE)
        //    this.startService(mServiceIntent)
        //}
//settingsManager.getBoolean("disable_automatic_data_downloads", true) &&

        // TODO RETURN TO TRUE
        



        // Audit-27: the DEBUG block that println()d every
        // provider host as manifest XML is gone — provider
        // URLs do not belong in logcat.
        handleAppIntent(intent)

        //ioSafe {
        //    runAutoUpdate()
        //}


        APIRepository.dubStatusActive = getApiDubstatusSettings()

        try {
            // this ensures that no unnecessary space is taken
            loadCache()
            File(filesDir, "exoplayer").deleteRecursively() // old cache
            // Audit-5 #2: the current cache directory
            // (cacheDir/exoplayer) is NOT registered with
            // deleteFileOnExit anymore. It hosts CS3IPlayer's
            // shared, process-lifetime SimpleCache; Audit-4 #21
            // removed the player's own registration but missed
            // this one, so every MainActivity destruction still
            // recursively deleted the directory from under the
            // live cache. The cache is bounded by its LRU
            // evictor and reclaimed by the system cache purge.
        } catch (e: Exception) {
            logError(e)
        }

        ioSafe {
            migrateResumeWatching()
        }

        main {
            val channelId =
                TvChannelUtils.getChannelId(this@MainActivity, getString(R.string.app_name))
            if (channelId == null) {
                Log.d("TvChannel", "Channel not found, creating")
                TvChannelUtils.createTvChannel(this@MainActivity)
            } else {
                Log.d("TvChannel", "Channel ID: $channelId")
            }
        }

        getKey<String>(USER_SELECTED_HOMEPAGE_API)?.let { homepage ->
            DataStoreHelper.currentHomePage = homepage
            removeKey(USER_SELECTED_HOMEPAGE_API)
        }

        try {
            if (getKey<Boolean>(HAS_DONE_SETUP_KEY, false) != true) {
                navController.navigate(R.id.navigation_setup_language)
                // If no plugins bring up extensions screen
            } else if (PluginManager.getPluginsOnline().isEmpty()
                && PluginManager.getPluginsLocal().isEmpty()
//                && PREBUILT_REPOSITORIES.isNotEmpty()
            ) {
                navController.navigate(
                    R.id.navigation_setup_extensions,
                    SetupFragmentExtensions.newInstance(false)
                )
            }
        } catch (t: Throwable) {
            // Fork fix: was Exception only; an Error from fragment
            // inflation on first run escaped and force closed the app.
            logError(t)
        }

//        Used to check current focus for TV
//        main {
//            while (true) {
//                delay(5000)
//                println("Current focus: $currentFocus")
//                showToast(this, currentFocus.toString(), Toast.LENGTH_LONG)
//            }
//        }

        attachBackPressedCallback("MainActivityDefault") {
            setNavigationBarColorCompat(R.attr.primaryGrayBackground)
            updateLocale()
            runDefault()
        }

        // Start the download queue
        DownloadQueueManager.init(this)
    }

    /** Biometric stuff **/
    override fun onAuthenticationSuccess() {
        biometricPending = false
        // make background (nav host fragment) visible again
        binding?.navHostFragment?.isInvisible = false
        pendingDeepLinkIntent?.let { pending ->
            pendingDeepLinkIntent = null
            handleAppIntent(pending)
        }
    }

    // Audit-27 #11: device lock removed while the app lock is on
    // used to finish() blindly on every launch, locking the user
    // out with no way to fix it. Offer a path to system Settings
    // to set a device lock again; retry on return. Closing the
    // app stays available, content stays hidden meanwhile.
    private var biometricAwaitingDeviceLock = false

    override fun onAuthenticationError() {
        pendingDeepLinkIntent = null
        if (!deviceHasPasswordPinLock(this) && !isFinishing && !isDestroyed) {
            biometricPending = true
            binding?.navHostFragment?.isInvisible = true
            AlertDialog.Builder(this)
                .setTitle(R.string.biometric_authentication_title)
                .setMessage(
                    "No device lock (PIN, pattern or password) is set, " +
                        "so CloudStream cannot be unlocked. Set a device " +
                        "lock in system Settings, then return here."
                )
                .setCancelable(false)
                .setPositiveButton("Open Settings") { _, _ ->
                    biometricAwaitingDeviceLock = true
                    try {
                        startActivity(
                            Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS)
                        )
                    } catch (t: Throwable) {
                        biometricAwaitingDeviceLock = false
                        finish()
                    }
                }
                .setNegativeButton("Close") { _, _ -> finish() }
                .show()
            return
        }
        biometricPending = false
        finish()
    }

    suspend fun checkGithubConnectivity(): Boolean {
        return try {
            app.get(
                "https://raw.githubusercontent.com/recloudstream/.github/master/connectivitycheck",
                timeout = 5
            ).text.trim() == "ok"
        } catch (t: Throwable) {
            false
        }
    }
}
