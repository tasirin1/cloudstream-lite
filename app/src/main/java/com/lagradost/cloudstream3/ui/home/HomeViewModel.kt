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
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.amap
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
import com.lagradost.cloudstream3.utils.AppContextUtils.filterSearchResultByFilmQuality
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

    private var currentPreviewList: List<SearchResponse> = listOf()

    private val _availableWatchStatusTypes =
        MutableLiveData<Pair<Set<WatchType>, Set<WatchType>>>()
    val availableWatchStatusTypes: LiveData<Pair<Set<WatchType>, Set<WatchType>>> =
        _availableWatchStatusTypes
    private val _bookmarks = MutableLiveData<Pair<Boolean, List<SearchResponse>>>()
    val bookmarks: LiveData<Pair<Boolean, List<SearchResponse>>> = _bookmarks

    private val _resumeWatching = MutableLiveData<List<SearchResponse>>()
    private val _preview = MutableLiveData<Resource<Pair<Boolean, List<LoadResponse>>>>()
    private val previewResponses = CopyOnWriteArrayList<LoadResponse>()
    // Audit-5 #40: this was a plain HashSet mutated from IO
    // coroutines alongside the (already copy-on-write) response
    // list — concurrent adds can corrupt a HashSet and lose
    // entries, desyncing the "added" bookkeeping from the list.
    private val previewResponsesAdded =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    val resumeWatching: LiveData<List<SearchResponse>> = _resumeWatching
    val preview: LiveData<Resource<Pair<Boolean, List<LoadResponse>>>> = _preview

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

    // this is soo over engineered, but idk how I can make it clean without making the main api harder to use :pensive:
    fun expand(name: String) = viewModelScope.launchSafe {
        expandAndReturn(name)
    }

    // returns the amount of items added and modifies current
    private suspend fun updatePreviewResponses(
        current: MutableList<LoadResponse>,
        alreadyAdded: MutableSet<String>,
        shuffledList: List<SearchResponse>,
        size: Int
    ): Int {
        var count = 0

        val addItems = arrayListOf<SearchResponse>()
        for (searchResponse in shuffledList) {
            // Audit-11 #7: the contains/add pair must be ONE
            // atomic step. The set is a synchronizedSet (each
            // single op atomic), but this loop runs concurrently
            // from the load() job and the load-more job — the
            // same URL could pass contains() in both before
            // either added it, producing duplicate preview rows.
            val isNew = synchronized(alreadyAdded) {
                if (alreadyAdded.contains(searchResponse.url)) {
                    false
                } else {
                    alreadyAdded.add(searchResponse.url)
                    true
                }
            }
            if (isNew) {
                addItems.add(searchResponse)
                if (++count >= size) {
                    break
                }
            }
        }

        // Audit-29 E#3: URLs are claimed before loading, and
        // loadMore cancels the previous job — a cancelled
        // batch kept its claims without ever adding the
        // responses, so those titles were skipped in the
        // preview carousel for the rest of the home session.
        // Release this batch's claims on cancellation so a
        // later load-more can retry them. (A completed load
        // that merely failed keeps its claim: retrying the
        // same broken title on every scroll would wedge
        // load-more on it.)
        val add = try {
            addItems.amap { searchResponse ->
                repo?.load(searchResponse.url)
            }.mapNotNull { if (it != null && it is Resource.Success) it.value else null }
        } catch (e: kotlinx.coroutines.CancellationException) {
            synchronized(alreadyAdded) {
                addItems.forEach { alreadyAdded.remove(it.url) }
            }
            throw e
        }
        current.addAll(add)
        return add.size
    }

    private var addJob: Job? = null
    fun loadMoreHomeScrollResponses() {
        // Audit-5 #40: the previous job was overwritten without
        // being cancelled, so rapid "load more" calls ran several
        // expanders concurrently over the shared preview lists.
        addJob?.cancel()
        val loadIndex = homeLoadIndex
        addJob = ioSafe {
            updatePreviewResponses(previewResponses, previewResponsesAdded, currentPreviewList, 1)
            if (loadIndex == homeLoadIndex) {
                _preview.postValue(Resource.Success((previewResponsesAdded.size < currentPreviewList.size) to previewResponses.toList()))
            }
        }
    }

    // Hero preview from the active category's first
    // items (in shelf order, not shuffled across every
    // category as before).
    private fun loadPreview(items: List<SearchResponse>, generation: Int) {
        previewResponses.clear()
        previewResponsesAdded.clear()
        currentPreviewList = items
        addJob?.cancel()
        if (items.isEmpty()) {
            _preview.postValue(Resource.Failure(false, "No homepage responses"))
            return
        }
        _preview.postValue(Resource.Loading())
        addJob = ioSafe {
            updatePreviewResponses(previewResponses, previewResponsesAdded, items, 3)
            if (generation != homeLoadIndex) return@ioSafe
            if (previewResponses.isEmpty()) {
                _preview.postValue(Resource.Failure(false, "No homepage responses"))
            } else {
                _preview.postValue(
                    Resource.Success(
                        (previewResponsesAdded.size < items.size) to previewResponses.toList()
                    )
                )
            }
        }
    }

    /** Chip tap: make [name] the one active home category. */
    fun selectCategory(name: String) {
        if (name == _activeCategory.value && expandable.containsKey(name)) return
        val generation = homeLoadIndex
        selectJob?.cancel()
        selectJob = ioSafe {
            // Cached category: no fetch, just switch.
            expandable[name]?.let { cached ->
                if (generation != homeLoadIndex) return@ioSafe
                _activeCategory.postValue(name)
                _page.postValue(Resource.Success(expandableSnapshot()))
                loadPreview(cached.list.list.toList(), generation)
                return@ioSafe
            }
            val currentRepo = repo ?: return@ioSafe
            val sectionIndex = currentRepo.mainPage.indexOfFirst { it.name == name }
            if (sectionIndex < 0) return@ioSafe
            currentRepo.waitForHomeDelay()
            if (generation != homeLoadIndex) return@ioSafe
            val data = currentRepo.getMainPage(1, sectionIndex)
            if (generation != homeLoadIndex) return@ioSafe
            if (data is Resource.Success) {
                var activeName: String? = null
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
                        if (list.name == name || activeName == null) {
                            activeName = list.name
                        }
                    }
                }
                val chosen = activeName
                if (chosen != null) {
                    _activeCategory.postValue(chosen)
                    _page.postValue(Resource.Success(expandableSnapshot()))
                    expandable[chosen]?.let {
                        loadPreview(it.list.list.toList(), generation)
                    }
                }
            }
            // On failure keep the previous active category
            // on screen; tapping the chip again retries.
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

        if (repo?.hasMainPage != true) {
            // Audit-23 #50: a previous provider's load-more
            // could still post Success over this None state.
            addJob?.cancel()
            _categoryNames.postValue(emptyList())
            _activeCategory.postValue(null)
            _page.postValue(Resource.Success(emptyMap()))
            _preview.postValue(Resource.Failure(false, "No homepage"))
            return@ioSafe
        }


        _page.postValue(Resource.Loading())
        _preview.postValue(Resource.Loading())
        // cancel the current preview expand as that is no longer relevant
        addJob?.cancel()

        // Single active category: with several declared
        // categories fetch ONLY the first one; the rest
        // load on chip tap (selectCategory). Providers
        // with a single/unnamed mainPage entry keep the
        // old fetch, their categories come from the
        // response lists and switching is cache-only.
        val declaredCategories = repo?.mainPage
            ?.map { it.name }?.filter { it.isNotBlank() }?.distinct()
            ?: emptyList()
        if (declaredCategories.size > 1) {
            _categoryNames.postValue(declaredCategories)
        }
        val firstCategoryIndex = if (declaredCategories.size > 1) {
            repo?.mainPage?.indexOfFirst { it.name == declaredCategories.first() }
        } else null
        val data = repo?.getMainPage(1, firstCategoryIndex)
        // Audit-27: a newer load claimed the generation while
        // this fetch was in flight — drop the stale result
        // instead of clearing/posting over the new home.
        if (generation != homeLoadIndex) return@ioSafe
        when (data) {
            is Resource.Success -> {
                try {
                    // Generation advanced + map cleared at the top
                    // of load() (Audit-9 #3); this clear only drops
                    // anything a same-generation expand added while
                    // the homepage fetch was in flight.
                    expandable.clear()
                    data.value.forEach { home ->
                        home?.items?.forEach { list ->
                            val filteredList =
                                context?.filterHomePageListByFilmQuality(list) ?: list
                            // Bug nyata 2026-12-20: provider
                            // sections with no items (MovieBoxHD
                            // Series/Fantasy/DC) rendered as bare
                            // headers. Hide empty sections.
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

                    // Active category = first non-empty
                    // shelf; chips = declared categories, or
                    // the response shelves for single-entry
                    // providers.
                    val activeName = expandable.keys.firstOrNull()
                    _activeCategory.postValue(activeName)
                    if (declaredCategories.size <= 1) {
                        _categoryNames.postValue(expandable.keys.toList())
                    }

                    // Audit-26 #79: publish the home sections
                    // FIRST. The preview fill loads up to 3
                    // full LoadResponses from the provider;
                    // awaiting it before posting _page held
                    // the whole home screen hostage to the
                    // slowest preview (or a hung provider
                    // call).
                    _page.postValue(Resource.Success(expandableSnapshot()))

                    val activeItems = activeName
                        ?.let { expandable[it]?.list?.list }
                        ?.distinctBy { it.url }?.toList()
                        ?: emptyList()
                    loadPreview(
                        context?.filterSearchResultByFilmQuality(activeItems)
                            ?: activeItems,
                        generation
                    )
                } catch (e: Exception) {
                    logError(e)
                }
            }

            is Resource.Failure -> {
                _categoryNames.postValue(emptyList())
                _activeCategory.postValue(null)
                @Suppress("UNNECESSARY_NOT_NULL_ASSERTION")
                _page.postValue(data!!)
                @Suppress("UNNECESSARY_NOT_NULL_ASSERTION")
                _preview.postValue(data!!)
            }

            else -> Unit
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

    fun queryTextChange(newText: String) {
        // do nothing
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