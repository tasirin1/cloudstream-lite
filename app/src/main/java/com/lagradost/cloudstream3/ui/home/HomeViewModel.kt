package com.lagradost.cloudstream3.ui.home

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.CloudStreamApp.Companion.context
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.debugWarning
import com.lagradost.cloudstream3.mvvm.launchSafe
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.APIRepository.Companion.noneApi
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.search.SEARCH_ACTION_FOCUSED
import com.lagradost.cloudstream3.ui.search.SearchClickCallback
import com.lagradost.cloudstream3.ui.search.SearchHelper
import com.lagradost.cloudstream3.ui.search.SearchFragment
import com.lagradost.cloudstream3.utils.AppContextUtils.filterHomePageListByFilmQuality
import com.lagradost.cloudstream3.utils.AppContextUtils.loadResult
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE_BACKUP
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStoreHelper.deleteAllResumeStateIds
import com.lagradost.cloudstream3.utils.DataStoreHelper.getAllResumeStateIds
import com.lagradost.cloudstream3.utils.DataStoreHelper.getAllWatchStateIds
import com.lagradost.cloudstream3.utils.DataStoreHelper.getBookmarkedData
import com.lagradost.cloudstream3.utils.DataStoreHelper.getCurrentAccount
import com.lagradost.cloudstream3.utils.DataStoreHelper.getLastWatched
import com.lagradost.cloudstream3.utils.DataStoreHelper.getResultWatchState
import com.lagradost.cloudstream3.utils.DataStoreHelper.getViewPos
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.util.EnumSet
import java.util.concurrent.CopyOnWriteArrayList

class HomeViewModel : ViewModel() {
    companion object {
        suspend fun getResumeWatching(): List<DataStoreHelper.ResumeWatchingResult>? {
            val resumeWatching = withContext(Dispatchers.IO) {
                getAllResumeStateIds()?.mapNotNull { id ->
                    getLastWatched(id)
                }?.sortedBy { -it.updateTime }
            }
            val resumeWatchingResult = withContext(Dispatchers.IO) {
                resumeWatching?.mapNotNull { resume ->
                    val headerCache = getKey<DownloadObjects.DownloadHeaderCached>(
                        DOWNLOAD_HEADER_CACHE,
                        resume.parentId.toString()
                    )

                    val data = if (headerCache == null) {
                        // We store resume watching data in download header cache
                        // Because downloads automatically pruned outdated download headers we
                        // removed resume watching data. We should restore the data for affected users.
                        val oldData = getKey<DownloadObjects.DownloadHeaderCached>(
                            DOWNLOAD_HEADER_CACHE_BACKUP,
                            resume.parentId.toString()
                        ) ?: return@mapNotNull null

                        // Restore data
                        setKey(DOWNLOAD_HEADER_CACHE, resume.parentId.toString(), oldData)
                        oldData
                    } else {
                        headerCache
                    }

                    val watchPos = getViewPos(resume.episodeId)

                    DataStoreHelper.ResumeWatchingResult(
                        data.name,
                        data.url,
                        data.apiName,
                        data.type,
                        data.poster,
                        watchPos,
                        resume.episodeId,
                        resume.parentId,
                        resume.episode,
                        resume.season,
                        resume.isFromDownload
                    )
                }
            }
            return resumeWatchingResult
        }
    }

    fun deleteResumeWatching() {
        deleteAllResumeStateIds()
        loadResumeWatching()
    }

    fun deleteBookmarks(list: List<SearchResponse>) {
        list.forEach { DataStoreHelper.deleteBookmarkedData(it.id) }
        loadStoredData()
    }

    var repo: APIRepository? = null

    private val _apiName = MutableLiveData<String>()
    val apiName: LiveData<String> = _apiName

    private val _currentAccount = MutableLiveData<DataStoreHelper.Account?>()
    val currentAccount: MutableLiveData<DataStoreHelper.Account?> = _currentAccount

    private val _availableWatchStatusTypes =
        MutableLiveData<Pair<Set<WatchType>, Set<WatchType>>>()
    val availableWatchStatusTypes: LiveData<Pair<Set<WatchType>, Set<WatchType>>> =
        _availableWatchStatusTypes
    private val _bookmarks = MutableLiveData<Pair<Boolean, List<SearchResponse>>>()
    val bookmarks: LiveData<Pair<Boolean, List<SearchResponse>>> = _bookmarks

    private val _resumeWatching = MutableLiveData<List<SearchResponse>>()
    val resumeWatching: LiveData<List<SearchResponse>> = _resumeWatching

    // Audit-23 #50: cancel the previous load — without a job
    // handle a slow older load could post over a newer one
    // (deleted continue-watching items reappearing, previous
    // account's bookmarks after an account switch).
    private var resumeJob: Job? = null
    private var storedJob: Job? = null

    private fun loadResumeWatching() {
        resumeJob?.cancel()
        resumeJob = viewModelScope.launchSafe {
        val resumeWatchingResult = getResumeWatching()
        resumeWatchingResult?.let {
            _resumeWatching.postValue(it)
        }
        }
    }

    fun loadStoredData(preferredWatchStatus: Set<WatchType>?) {
        storedJob?.cancel()
        storedJob = viewModelScope.launchSafe {
        val watchStatusIds = withContext(Dispatchers.IO) {
            getAllWatchStateIds()?.map { id ->
                Pair(id, getResultWatchState(id))
            }
        }?.distinctBy { it.first } ?: return@launchSafe

        val length = WatchType.entries.size
        val currentWatchTypes = mutableSetOf<WatchType>()

        for (watch in watchStatusIds) {
            currentWatchTypes.add(watch.second)
            if (currentWatchTypes.size >= length) {
                break
            }
        }

        currentWatchTypes.remove(WatchType.NONE)

        if (currentWatchTypes.size <= 0) {
            DataStoreHelper.homeBookmarkedList = intArrayOf()
            _availableWatchStatusTypes.postValue(setOf<WatchType>() to setOf())
            _bookmarks.postValue(Pair(false, ArrayList()))
            return@launchSafe
        }

        val watchPrefNotNull = preferredWatchStatus ?: EnumSet.of(currentWatchTypes.first())

        DataStoreHelper.homeBookmarkedList = watchPrefNotNull.map { it.internalId }.toIntArray()
        _availableWatchStatusTypes.postValue(

            watchPrefNotNull to
                    currentWatchTypes,

            )

        val list = withContext(Dispatchers.IO) {
            watchStatusIds.filter { watchPrefNotNull.contains(it.second) }
                .mapNotNull { getBookmarkedData(it.first) }
                .sortedBy { -it.latestUpdatedTime }
        }
        _bookmarks.postValue(Pair(true, list))
        }
    }

    private var onGoingLoad: Job? = null
    private var isCurrentlyLoadingName: String? = null
    private fun loadAndCancel(api: MainAPI) {
        onGoingLoad?.cancel()
        selectJob?.cancel()
        selectIndex++
        isCurrentlyLoadingName = api.name
        // Audit-27: claim the generation HERE, on the caller
        // thread. load() used to increment homeLoadIndex
        // inside its async job, so two rapid loads could run
        // out of order: the older job resumed after the newer
        // one, cleared/rebuilt expandable and posted its stale
        // provider over the new home (cancellation alone does
        // not stop a provider call that ignores it).
        val generation = ++homeLoadIndex
        onGoingLoad = load(api, generation)
    }

    data class ExpandableHomepageList(
        var list: HomePageList,
        var currentPage: Int,
        var hasNext: Boolean,
    )

    // Audit-6 #11: synchronized + snapshot-posted, same fix as
    // SearchViewModel in Audit-6 #10 — load() mutates this map
    // on ioSafe while the fragment iterates the posted instance
    // on the main thread with no try/catch, so a concurrent
    // clear/rebuild could crash the Home screen with a CME.
    private val expandable: MutableMap<String, ExpandableHomepageList> =
        java.util.Collections.synchronizedMap(mutableMapOf())

    private fun expandableSnapshot(): Map<String, ExpandableHomepageList> =
        synchronized(expandable) { LinkedHashMap(expandable) }

    private val _page =
        MutableLiveData<Resource<Map<String, ExpandableHomepageList>>>(Resource.Loading())
    val page: LiveData<Resource<Map<String, ExpandableHomepageList>>> = _page

    // CineFlow-style single active category: the home
    // screen shows ONE category full-grid instead of
    // every shelf at once. Category names come from the
    // provider's mainPage declaration, so chips render
    // without fetching; only the active category is
    // fetched, switching a chip fetches that category
    // (already fetched categories stay cached in
    // expandable for this provider load).
    private val _categoryNames = MutableLiveData<List<String>>(emptyList())
    val categoryNames: LiveData<List<String>> = _categoryNames
    private val _activeCategory = MutableLiveData<String?>(null)
    val activeCategory: LiveData<String?> = _activeCategory
    private var selectJob: Job? = null
    // Audit-30 #5: chip-tap generation, claimed on the
    // caller thread like homeLoadIndex. Cancelling
    // selectJob alone does not stop a provider call that
    // ignores cancellation: a slow first tap could post
    // its category over a newer second tap.
    @Volatile private var selectIndex = 0

    // Audit-8 #7: home-load generation. load() clears and
    // rebuilds the expandable map on provider/account switch or
    // plugin reload; an in-flight load-more from the PREVIOUS
    // home used to resume into the new map, injecting the old
    // provider's page-2 items and overwriting the new section's
    // page counter. expandAndReturn captures this and drops
    // stale results (same pattern as SearchViewModel, Audit-8
    // #6).
    @Volatile private var homeLoadIndex = 0

    // Audit-6 #12: synchronized so the claim in expandAndReturn
    // (Set.add returning false when already present) is atomic.
    val lock: MutableSet<String> =
        java.util.Collections.synchronizedSet(mutableSetOf())

    suspend fun expandAndReturn(name: String): ExpandableHomepageList? {
        // Audit-6 #12: the old check-then-add let two concurrent
        // expands for the same section both pass (double fetch,
        // currentPage advanced twice, a results page silently
        // skipped), and the remove at the end had no try/finally,
        // so a cancellation mid-fetch locked the section's
        // load-more until app restart. Claim atomically; release
        // in finally.
        // Audit-23 #50: lock key includes the generation — a
        // slow expand from the previous home locked the new
        // home's same-named section, and scroll already counted
        // the attempt so load-more never retried.
        val loadIndex = homeLoadIndex
        val lockKey = "$loadIndex:$name"
        if (!lock.add(lockKey)) return null

        try {
        repo?.apply {
            waitForHomeDelay()
            // Audit-27: home reloaded during the delay — repo
            // is now the NEW provider; expanding the old
            // section name against it mixes providers.
            if (loadIndex != homeLoadIndex) return null

            expandable[name]?.let { current ->
                // Audit-29 E#2: the row adapter's hasNext can
                // lag one emission behind the final page, so a
                // scroll at the end fetched one page past the
                // end (and advanced the counter) instead of
                // stopping. The ViewModel state is the truth.
                if (!current.hasNext) return current

                // Audit-28: exact section name only. A name
                // not in mainPage (synthetic/renamed section)
                // used to pass index -1 to the provider; a
                // response list with a different name used to
                // advance THAT section's page counter with
                // this section's page.
                val sectionIndex = mainPage.indexOfFirst { it.name == name }
                if (sectionIndex < 0) {
                    current.hasNext = false
                    if (loadIndex == homeLoadIndex) {
                        _page.postValue(Resource.Success(expandableSnapshot()))
                    }
                    return expandable[name]
                }
                val nextPage = current.currentPage + 1
                val next = getMainPage(nextPage, sectionIndex)
                // Audit-8 #7: home was reloaded while this page
                // was loading — drop the stale page entirely.
                if (loadIndex != homeLoadIndex) return null
                if (next is Resource.Success) {
                    next.value.filterNotNull().forEach { main ->
                        main.items.filter { it.name == name }.forEach { newList ->
                            expandable[name]?.apply {
                                // An empty page claiming hasNext
                                // would fetch pages forever.
                                hasNext = main.hasNext &&
                                    newList.list.isNotEmpty()
                                currentPage = nextPage

                                debugWarning({ newList.list.any { outer -> this.list.list.any { it.url == outer.url } } }) {
                                    "Expanded contained an item that was previously already in the list\n${list.name} = ${this.list.list}\n${newList.name} = ${newList.list}"
                                }

                                this.list.list += newList.list
                                // Audit-5 #13: distinctBy returns a
                                // NEW list — the result used to be
                                // discarded here, so the dedup did
                                // nothing and overlapping pages
                                // accumulated duplicate posters.
                                this.list.list = this.list.list.distinctBy { it.url }
                            }
                        }
                    }
                }
                // Audit-28: on failure keep hasNext and the
                // page counter untouched so load-more can
                // retry; it used to set hasNext = false,
                // killing the section for the session after
                // one transient error.
            }
            if (loadIndex == homeLoadIndex) {
                _page.postValue(Resource.Success(expandableSnapshot()))
            }
        }

        return expandable[name]
        } finally {
            lock -= lockKey
        }
    }

    fun expand(name: String) = viewModelScope.launchSafe {
        expandAndReturn(name)
    }

    /** Chip tap: make [name] the one active home category. */
    fun selectCategory(name: String) {
        if (name == _activeCategory.value && expandable.containsKey(name)) return
        val generation = homeLoadIndex
        val selectGeneration = ++selectIndex
        selectJob?.cancel()
        selectJob = ioSafe {
            // Cached category: no fetch, just switch.
            expandable[name]?.let { cached ->
                if (generation != homeLoadIndex ||
                    selectGeneration != selectIndex
                ) return@ioSafe
                _activeCategory.postValue(name)
                _page.postValue(Resource.Success(expandableSnapshot()))
                return@ioSafe
            }
            // Audit-30 #6: every dead end below re-posts
            // the still-active category so the chip row
            // unchecks the tapped chip (it checks itself
            // optimistically on tap) instead of leaving
            // two chips checked over the old shelf.
            fun resyncChips() {
                if (generation == homeLoadIndex &&
                    selectGeneration == selectIndex
                ) {
                    _activeCategory.postValue(_activeCategory.value)
                }
            }
            val currentRepo = repo ?: run { resyncChips(); return@ioSafe }
            val sectionIndex = currentRepo.mainPage.indexOfFirst { it.name == name }
            if (sectionIndex < 0) {
                resyncChips()
                return@ioSafe
            }
            currentRepo.waitForHomeDelay()
            if (generation != homeLoadIndex ||
                selectGeneration != selectIndex
            ) return@ioSafe
            val data = currentRepo.getMainPage(1, sectionIndex)
            if (generation != homeLoadIndex ||
                selectGeneration != selectIndex
            ) return@ioSafe
            if (data is Resource.Success) {
                var foundRequested = false
                data.value.forEach { home ->
                    home?.items?.forEach { list ->
                        val filteredList =
                            context?.filterHomePageListByFilmQuality(list) ?: list
                        if (filteredList.list.isEmpty()) return@forEach
                        expandable[list.name] = ExpandableHomepageList(
                            filteredList.copy(
                                list = CopyOnWriteArrayList(filteredList.list)
                            ), 1, home.hasNext
                        )
                        if (list.name == name) foundRequested = true
                    }
                }
                // Audit-30 #6: only the tapped category may
                // become active. An empty/renamed response
                // used to activate the first other shelf in
                // the payload, showing one category's
                // posters under another category's chip.
                // Other shelves are still cached above.
                if (foundRequested) {
                    _activeCategory.postValue(name)
                    _page.postValue(Resource.Success(expandableSnapshot()))
                } else {
                    resyncChips()
                }
            } else {
                // On failure keep the previous active
                // category on screen; tapping again retries.
                resyncChips()
            }
        }
    }

    private fun load(api: MainAPI, generation: Int): Job = ioSafe {
        // Audit-9 #3 / Audit-27: the generation was claimed
        // synchronously by loadAndCancel; if a newer load has
        // already claimed the next one, this job is stale
        // before it even starts — do not touch repo/apiName.
        if (generation != homeLoadIndex) return@ioSafe
        repo = APIRepository(api)

        _apiName.postValue(repo?.name)
        expandable.clear()
        // Audit-30 #7: clear the previous provider's
        // categories/active shelf up front. They used to
        // survive the whole Loading phase (and, for
        // single-entry providers, until success), so the
        // old chips stayed tappable against the new repo
        // and the fragment could keep the old grid when
        // the new first shelf name differed.
        _categoryNames.postValue(emptyList())
        _activeCategory.postValue(null)

        if (repo?.hasMainPage != true) {
            _categoryNames.postValue(emptyList())
            _activeCategory.postValue(null)
            _page.postValue(Resource.Success(emptyMap()))
            return@ioSafe
        }


        _page.postValue(Resource.Loading())

        // Single active category: with several declared
        // categories fetch ONLY the first one; the rest
        // load on chip tap (selectCategory). Providers
        // with a single/unnamed mainPage entry keep the
        // old fetch, their categories come from the
        // response lists and switching is cache-only.
        val declaredCategories = repo?.mainPage
            ?.map { it.name }?.filter { it.isNotBlank() }?.distinct()
            ?: emptyList()
        // Audit-30 #7: an empty first declared category
        // used to land on a blank grid with no active
        // chip. Try the next declared categories (bounded,
        // so an all-empty provider cannot serial-fetch
        // every chip at startup); chips post only with
        // the result, so no chip is tappable mid-load.
        val attemptIndices: List<Int?> = if (declaredCategories.size > 1) {
            declaredCategories.take(4).map { name ->
                repo?.mainPage?.indexOfFirst { it.name == name }
            }
        } else {
            listOf(null)
        }
        var lastFailure: Resource.Failure? = null
        var sawSuccess = false
        for ((attempt, categoryIndex) in attemptIndices.withIndex()) {
            val data = repo?.getMainPage(1, categoryIndex)
            // Audit-27: a newer load claimed the generation
            // while this fetch was in flight — drop the
            // stale result instead of posting over the
            // new home.
            if (generation != homeLoadIndex) return@ioSafe
            when (data) {
                is Resource.Success -> {
                    sawSuccess = true
                    try {
                        if (attempt == 0) {
                            // Generation advanced + map cleared
                            // at the top of load() (Audit-9 #3);
                            // this clear only drops anything a
                            // same-generation expand added while
                            // the homepage fetch was in flight.
                            expandable.clear()
                        }
                        data.value.forEach { home ->
                            home?.items?.forEach { list ->
                                val filteredList =
                                    context?.filterHomePageListByFilmQuality(list) ?: list
                                // Bug nyata 2026-12-20: provider
                                // sections with no items
                                // rendered as bare headers.
                                // Hide empty sections.
                                if (filteredList.list.isEmpty()) return@forEach
                                expandable[list.name] =
                                    ExpandableHomepageList(
                                        filteredList.copy(
                                            list = CopyOnWriteArrayList(
                                                filteredList.list
                                            )
                                        ), 1, home.hasNext
                                    )
                            }
                        }
                    } catch (e: Exception) {
                        logError(e)
                        // Audit-30 #11: a processing failure
                        // used to leave the page in Loading
                        // forever; surface it as a failure.
                        if (expandable.isEmpty()) {
                            lastFailure = Resource.Failure(
                                false, e.message ?: "Failed to load"
                            )
                        }
                    }
                    if (expandable.isNotEmpty()) break
                }

                is Resource.Failure -> {
                    lastFailure = data
                    // A first-fetch failure is a provider
                    // failure; after an empty success, keep
                    // trying the next declared category.
                    if (!sawSuccess) break
                }

                else -> Unit
            }
        }
        if (generation != homeLoadIndex) return@ioSafe
        if (expandable.isNotEmpty() || sawSuccess) {
            // Active category = first non-empty shelf;
            // chips = declared categories, or the response
            // shelves for single-entry providers. All-empty
            // still posts chips so another category can be
            // tapped instead of a dead blank grid.
            _activeCategory.postValue(expandable.keys.firstOrNull())
            _categoryNames.postValue(
                if (declaredCategories.size > 1) declaredCategories
                else expandable.keys.toList()
            )
            _page.postValue(Resource.Success(expandableSnapshot()))
        } else if (lastFailure != null) {
            _categoryNames.postValue(emptyList())
            _activeCategory.postValue(null)
            _page.postValue(lastFailure)
        }
        if (generation == homeLoadIndex) {
            isCurrentlyLoadingName = null
        }
    }

    fun click(callback: SearchClickCallback) {
        if (callback.action != SEARCH_ACTION_FOCUSED) {
            SearchHelper.handleSearchClickCallback(callback)
        }
    }

    private val _popup = MutableLiveData<Pair<ExpandableHomepageList, (() -> Unit)?>?>(null)
    val popup: LiveData<Pair<ExpandableHomepageList, (() -> Unit)?>?> = _popup

    fun popup(list: ExpandableHomepageList?, deleteCallback: (() -> Unit)? = null) {
        if (list == null)
            _popup.postValue(null)
        else
            _popup.postValue(list to deleteCallback)
    }

    private fun bookmarksUpdated(unused: Boolean) {
        reloadStored()
    }

    private fun afterPluginsLoaded(forceReload: Boolean) {
        loadAndCancel(DataStoreHelper.currentHomePage, forceReload)
    }

    private fun afterMainPluginsLoaded(unused: Boolean = false) {
        loadAndCancel(DataStoreHelper.currentHomePage, false)
    }

    private fun reloadHome(unused: Boolean = false) {
        loadAndCancel(DataStoreHelper.currentHomePage, true)
    }

    private fun reloadAccount(unused: Boolean = false) {
        _currentAccount.postValue(
            getCurrentAccount()
        )
    }

    init {
        MainActivity.bookmarksUpdatedEvent += ::bookmarksUpdated
        MainActivity.afterPluginsLoadedEvent += ::afterPluginsLoaded
        MainActivity.mainPluginsLoadedEvent += ::afterMainPluginsLoaded
        MainActivity.reloadHomeEvent += ::reloadHome
        MainActivity.reloadAccountEvent += ::reloadAccount
    }

    override fun onCleared() {
        MainActivity.bookmarksUpdatedEvent -= ::bookmarksUpdated
        MainActivity.afterPluginsLoadedEvent -= ::afterPluginsLoaded
        MainActivity.mainPluginsLoadedEvent -= ::afterMainPluginsLoaded
        MainActivity.reloadHomeEvent -= ::reloadHome
        MainActivity.reloadAccountEvent -= ::reloadAccount
        super.onCleared()
    }

    fun queryTextSubmit(query: String) {
        // Slim #23: QuickSearch is gone; home search lands on the
        // normal search screen (all providers, not just this one).
        activity.navigate(R.id.navigation_search, SearchFragment.newInstance(query))
    }

    fun loadStoredData() {
        val list = EnumSet.noneOf(WatchType::class.java)
        DataStoreHelper.homeBookmarkedList.map { WatchType.fromInternalId(it) }.let {
            list.addAll(it)
        }
        loadStoredData(list)
    }

    fun reloadStored() {
        loadResumeWatching()
        loadStoredData()
    }

    fun click(load: LoadClickCallback) {
        loadResult(load.response.url, load.response.apiName, load.response.name, load.action)
    }

    // only save the key if it is from UI, as we don't want internal functions changing the setting
    @Volatile private var homeRequestIndex = 0

    fun loadAndCancel(
        preferredApiName: String?,
        forceReload: Boolean = true,
        fromUI: Boolean = false
    ): kotlinx.coroutines.Job {
        // Audit-24 #41: capture order on the caller thread —
        // a slow older request must not overwrite a newer pick.
        val requestIndex = ++homeRequestIndex
        return ioSafe {
            if (requestIndex != homeRequestIndex) return@ioSafe
            // Since plugins are loaded in stages this function can get called multiple times.
            // The issue with this is that the homepage may be fetched multiple times while the first request is loading
            // api?.let { expandable[it.name]?.list?.list?.isNotEmpty() } == true
            val currentPage = page.value

            // if we don't need to reload and we have a valid homepage or currently loading the same thing then return
            val currentLoading = isCurrentlyLoadingName
            if (!forceReload && (currentPage is Resource.Success && currentPage.value.isNotEmpty() || (currentLoading != null && currentLoading == preferredApiName))) {
                return@ioSafe
            }

            val api = getApiFromNameNull(preferredApiName)
            if (preferredApiName == noneApi.name) {
                // no homepage provider
                if (fromUI) DataStoreHelper.currentHomePage = noneApi.name
                loadAndCancel(noneApi)
            } else if (api == null) {
                // API is not found aka not loaded or removed, post the loading
                // progress if waiting for plugins, otherwise nothing
                if (PluginManager.loadedOnlinePlugins || PluginManager.isSafeMode()) {
                    loadAndCancel(noneApi)
                } else {
                    // Perf2 #1: home provider is not loaded yet
                    // (clone, local, or removed) — first use.
                    PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_requestDeferredPluginsLoaded()
                    _page.postValue(Resource.Loading())
                    if (preferredApiName != null)
                        _apiName.postValue(preferredApiName)
                }
            } else {
                // if the api is found, then set it to it and save key
                if (fromUI) DataStoreHelper.currentHomePage = api.name
                loadAndCancel(api)
            }
            if (requestIndex == homeRequestIndex) reloadAccount()
        }
    }
}