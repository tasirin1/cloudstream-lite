package com.lagradost.cloudstream3.ui.library

import androidx.annotation.StringRes
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.throwAbleToResource
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.syncproviders.SyncRepo
import com.lagradost.cloudstream3.syncproviders.SyncAPI
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStoreHelper.currentAccount

enum class ListSorting(@StringRes val stringRes: Int) {
    Query(R.string.none),
    RatingHigh(R.string.sort_rating_desc),
    RatingLow(R.string.sort_rating_asc),
    UpdatedNew(R.string.sort_updated_new),
    UpdatedOld(R.string.sort_updated_old),
    AlphabeticalA(R.string.sort_alphabetical_a),
    AlphabeticalZ(R.string.sort_alphabetical_z),
    ReleaseDateNew(R.string.sort_release_date_new),
    ReleaseDateOld(R.string.sort_release_date_old),
}

const val LAST_SYNC_API_KEY = "last_sync_api"

class LibraryViewModel : ViewModel() {
    fun switchPage(page: Int) {
        // Audit-29 E#4: TabLayout.selectedTabPosition is -1
        // while tabs are being rebuilt; storing it hid every
        // page (the fragment shows only the page whose tag
        // equals currentPage) and fed setCurrentItem(-1).
        if (page < 0) return
        _currentPage.postValue(page)
    }

    private val _currentPage: MutableLiveData<Int> = MutableLiveData(0)
    val currentPage: LiveData<Int> = _currentPage

    private val _pages: MutableLiveData<Resource<List<SyncAPI.Page>>> = MutableLiveData(null)
    val pages: LiveData<Resource<List<SyncAPI.Page>>> = _pages

    private val _currentApiName: MutableLiveData<String> = MutableLiveData("")
    val currentApiName: LiveData<String> = _currentApiName

    private val availableSyncApis
        get() = AccountManager.syncApis.filter { it.isAvailable }

    // Audit-28: the sync API was resolved once at ViewModel
    // creation from the then-current account. Switching
    // account fired reloadLibraryEvent, but reloadPages kept
    // fetching the OLD account's sync API (and its persisted
    // selection), so the library showed the previous
    // profile's lists. Resolve per account, and only persist
    // an explicit user switch — a refresh must not overwrite
    // the stored selection when a provider is temporarily
    // unavailable.
    private fun resolveSyncApi() = availableSyncApis.let { allApis ->
        val lastSelection = getKey<String>("$currentAccount/$LAST_SYNC_API_KEY")
        allApis.firstOrNull { it.name == lastSelection } ?: allApis.firstOrNull()
    }

    private var _currentSyncApi: SyncRepo? = resolveSyncApi()
    val currentSyncApi get() = _currentSyncApi

    private fun setCurrentSyncApi(api: SyncRepo?, persist: Boolean) {
        _currentSyncApi = api
        if (persist) {
            setKey("$currentAccount/$LAST_SYNC_API_KEY", api?.name)
        }
    }

    private var loadedAccount: String = currentAccount

    val availableApiNames: List<String>
        get() = availableSyncApis.map { it.name }

    var sortingMethods = emptyList<ListSorting>()
        private set

    var currentSortingMethod: ListSorting? = sortingMethods.firstOrNull()
        private set

    fun switchList(name: String) {
        // Audit-5 #15: look the name up in ONE snapshot of the
        // API list. The old code indexed availableSyncApis with
        // an indexOf() computed over a separately rebuilt name
        // list — an unknown name gave -1 (IndexOutOfBounds crash)
        // and any drift between the two live-backed lists
        // selected the wrong API. Unknown name now keeps the
        // current API.
        setCurrentSyncApi(
            availableSyncApis.firstOrNull { it.name == name } ?: currentSyncApi,
            persist = true
        )
        _currentApiName.postValue(currentSyncApi?.name)
        reloadPages(true)
    }

    /**
     * Audit-28: library search used to call
     * sort(ListSorting.Query, query), which persisted Query
     * as the sorting mode — the user's chosen sorting was
     * overwritten by every search and never restored when
     * the query cleared. Search by relevance without
     * touching the persisted/current sorting; clearing the
     * query re-applies the chosen sorting.
     */
    fun search(query: String?) {
        if (query.isNullOrBlank()) {
            sort(currentSortingMethod ?: ListSorting.Query, null, persist = false)
        } else {
            sort(ListSorting.Query, query, persist = false)
        }
    }

    fun sort(method: ListSorting, query: String? = null, persist: Boolean = true) {
        // Audit-11 #8: capture the reload generation — sort()
        // used to post unconditionally, so a sort of the OLD
        // list finishing after an account/API switch overwrote
        // the new account's pages (and reloadPages(false) then
        // refused to reload because pages were non-empty).
        // Audit-12 #6: capture it HERE, on the caller thread —
        // #8 sampled it inside the ioSafe coroutine, so a sort
        // whose coroutine started late could arm itself with
        // the NEW generation for the OLD pages and still pass
        // the guard. reloadPages samples at call time too.
        val sortGeneration = ++librarySortIndex
        val reloadGeneration = libraryLoadIndex
        ioSafe {
            val value = _pages.value ?: return@ioSafe
            if (value is Resource.Success) {
                sort(method, query, value.value, sortGeneration, reloadGeneration, persist)
            }
        }
    }

    // Audit-23 #50: sorts have their own generation — two
    // rapid sorts could finish out of order, and the stale
    // one persisted its method and mutated page order before
    // the reload-generation check ever ran.
    @Volatile private var librarySortIndex = 0

    private fun sort(
        method: ListSorting,
        query: String? = null,
        items: List<SyncAPI.Page>,
        generation: Int? = null,
        reloadGeneration: Int? = null,
        persist: Boolean = true
    ) {
        if (generation != null && generation != librarySortIndex) return
        if (reloadGeneration != null && reloadGeneration != libraryLoadIndex) return
        items.forEach { page ->
            page.sort(method, query)
        }
        // Audit-11 #8: a newer reload started while sorting —
        // these pages are stale, do not post them.
        // Audit-24 #34: recheck BEFORE persisting the method.
        if (reloadGeneration != null && reloadGeneration != libraryLoadIndex) return
        if (generation != null && generation != librarySortIndex) return
        if (persist) {
            currentSortingMethod = method
            DataStoreHelper.librarySortingMode = method.ordinal
        }
        _pages.postValue(Resource.Success(items))
    }

    // Audit-9 #4: reload generation — reloadPages had no job
    // tracking or staleness guard at all, so switching sync API
    // mid-fetch let the slower, older fetch finish last and
    // overwrite the new API's library (and sorting methods).
    @Volatile private var libraryLoadIndex = 0

    fun reloadPages(forceReload: Boolean) {
        // Audit-28: account switch (reloadLibraryEvent(true))
        // or a sync login/logout changing availability must
        // re-resolve the sync API for the CURRENT account
        // before fetching, and drop the old account's sorting
        // state and page position.
        val accountChanged = loadedAccount != currentAccount
        if (accountChanged ||
            (forceReload && availableSyncApis.none { it === currentSyncApi })
        ) {
            loadedAccount = currentAccount
            setCurrentSyncApi(resolveSyncApi(), persist = false)
            sortingMethods = emptyList()
            currentSortingMethod = null
            _currentPage.postValue(0)
            _currentApiName.postValue(currentSyncApi?.name ?: "")
        }
        // Only skip loading if its not forced and pages is not empty
        if (!forceReload && (pages.value as? Resource.Success)?.value?.isNotEmpty() == true &&
            currentSyncApi?.requireLibraryRefresh != true
        ) return

        val loadIndex = ++libraryLoadIndex
        val repo = currentSyncApi
        if (repo == null) {
            // Audit-28: no sync API for this account — post an
            // honest empty library instead of leaving the
            // previous account's pages (and loading overlay)
            // on screen forever.
            _currentApiName.postValue("")
            _pages.postValue(Resource.Success(emptyList()))
            return
        }
        ioSafe {
            repo.let { repo ->
                if (loadIndex != libraryLoadIndex) return@let
                _currentApiName.postValue(repo.name)
                _pages.postValue(Resource.Loading())
                val libraryResource = repo.library()
                if (loadIndex != libraryLoadIndex) return@let
                val err = libraryResource.exceptionOrNull()
                if (err != null) {
                    _pages.postValue(throwAbleToResource(err))
                    return@let
                }
                val library = libraryResource.getOrNull()
                if (library == null) {
                    _pages.postValue(Resource.Failure(false, "Unable to fetch library"))
                    return@let
                }

                sortingMethods = library.supportedListSorting.toList()
                repo.requireLibraryRefresh = false

                val pages = library.allLibraryLists.map {
                    SyncAPI.Page(
                        it.name,
                        it.items
                    )
                }

                val desiredSortingMethod =
                    ListSorting.entries.getOrNull(DataStoreHelper.librarySortingMode)
                if (desiredSortingMethod != null && library.supportedListSorting.contains(
                        desiredSortingMethod
                    )
                ) {
                    sort(
                        desiredSortingMethod, null, pages,
                        ++librarySortIndex, loadIndex
                    )
                } else {
                    // null query = no sorting; do not persist
                    // Query over the user's chosen mode just
                    // because this API does not support it.
                    currentSortingMethod = ListSorting.Query
                    sort(
                        ListSorting.Query, null, pages,
                        ++librarySortIndex, loadIndex, persist = false
                    )
                }
            }
        }
    }

    init {
        MainActivity.reloadLibraryEvent += ::reloadPages
    }

    override fun onCleared() {
        MainActivity.reloadLibraryEvent -= ::reloadPages
        super.onCleared()
    }
}
