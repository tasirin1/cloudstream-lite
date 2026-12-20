package com.lagradost.cloudstream3.ui.player

import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.launchSafe
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safeApiCall
import com.lagradost.cloudstream3.ui.player.source_priority.ProfileSettings
import com.lagradost.cloudstream3.ui.player.source_priority.QualityDataHelper
import com.lagradost.cloudstream3.ui.player.source_priority.QualityDataHelper.getLinkPriority
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.cloudstream3.utils.videoskip.SkipAPI
import com.lagradost.cloudstream3.utils.videoskip.VideoSkipStamp
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jetbrains.annotations.Contract
import java.util.concurrent.ConcurrentHashMap
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe

typealias VideoLink = Pair<ExtractorLink?, ExtractorUri?>

data class GeneratorState(
    val meta: Any?,
    val nextMeta: Any?,
    val allMeta: List<*>?,
    val response: LoadResponse?,
    val index: Int,
    val id: Int?,
)

data class DisplayLink(
    val link: VideoLink,
    // If the link should be displayed and used by the player
    val shouldUseLink: Boolean,
    val priority: Int
)

/** Immutable state of all current links relevant to displaying the video */
// @MustUseReturnValues
// @Immutable
data class VideoState(
    val subtitles: PersistentSet<SubtitleData> = persistentSetOf(),
    val links: PersistentSet<VideoLink> = persistentSetOf(),
    val erroredLinks: PersistentSet<VideoLink> = persistentSetOf(),
    val stamps: PersistentList<VideoSkipStamp> = persistentListOf(),
    val loading: Resource<Unit> = Resource.Loading(),
    val generatorState: GeneratorState? = null,
    val instance: Int,
) {
    /**
     * This acts as a local cache for sorted links that are not copied over by the copy constructor.
     *
     * sortedBy is not exactly expensive, but each hasNextMirror does it again, so this alleviates unnecessary recomputation
     * */
    private val sortedLinks: ConcurrentHashMap<Int, List<DisplayLink>> = ConcurrentHashMap()

    /**
     * The cache is guaranteed to be up to date link-wise due to the immutable links.
     * However, hideNegativeSources and hideErrorSources could be updated, which requires clearing the cache.
     */
    fun clearSortedLinksCache() = sortedLinks.clear()

    private fun hasLinkErrored(link: VideoLink): Boolean {
        // Audit-14 #19: erroredLinks is a PersistentSet — the
        // old any{} scan made every sortLinks() call linear in
        // the errored count for EVERY link.
        return link in erroredLinks
    }

    /**
     * Audit-14 #19: copy() re-initializes body properties, so
     * the sorted-links cache died on every state copy — each
     * arriving subtitle/stamp re-sorted the full link list.
     * Copies that do not touch links/erroredLinks (the sort
     * inputs) may inherit the cache; link-changing copies
     * deliberately start empty.
     */
    private fun inheritSortedLinksCache(newState: VideoState): VideoState {
        newState.sortedLinks.putAll(this.sortedLinks)
        return newState
    }

    private fun VideoLink.toDisplayLink(
        qualityProfile: Int,
        hideNegativeSources: Boolean,
        hideErrorSources: Boolean
    ): DisplayLink {
        val priority = getLinkPriority(qualityProfile, this.first)
        val shouldHideLink =
            (hideNegativeSources && priority < 0) || (hideErrorSources && hasLinkErrored(this))
        val displayLink = DisplayLink(this, !shouldHideLink, priority)

        return displayLink
    }

    // Modifying sortedLinks is not considered a "visible" side effect, and rerunning it does not change the result
    // It is by all standards, idempotent and by extension also pure as it has no "visible" side effect
    /** Returns .links in the sorted order according to the qualityProfile.
     * Use .links if order is not needed */
    @Contract(pure = true)
    fun sortLinks(qualityProfile: Int): List<DisplayLink> {
        sortedLinks[qualityProfile]?.let {
            return it
        }

        val hideNegativeSources =
            QualityDataHelper.getProfileSetting(qualityProfile, ProfileSettings.HideNegativeSources)
        val hideErrorSources =
            QualityDataHelper.getProfileSetting(qualityProfile, ProfileSettings.HideErrorSources)

        return links.map { link ->
            // negative because we want to sort highest quality first
            link.toDisplayLink(qualityProfile, hideNegativeSources, hideErrorSources)
        }.sortedBy {
            // negative because we want to sort highest quality first
            -it.priority
        }.also { value -> sortedLinks[qualityProfile] = value }
    }

    // Audit-14 #61: eight add/set overloads that no caller
    // used (add(VideoSkipStamp), add(Collection<VideoLink>),
    // add(Collection<VideoSkipStamp>), set(SubtitleData),
    // set(VideoLink), set(VideoSkipStamp),
    // set(Collection<SubtitleData>), set(Collection<VideoLink>))
    // removed — only the overloads below have call sites.
    @Contract(pure = true)
    fun add(item: SubtitleData): VideoState =
        inheritSortedLinksCache(copy(subtitles = subtitles.add(item)))

    // Audit-27: ExtractorLink is not a data class, so the
    // PersistentSet never deduped provider duplicates of the
    // same URL. Dedup on URL + headers (+referer): the same
    // URL with different headers is a different mirror (the
    // header-carrying variant may be the only one that plays)
    // and must not be dropped.
    private fun VideoLink.dedupKey(): String? {
        first?.let { link ->
            val headers = link.headers.entries
                .map { it.key.lowercase() to it.value }
                .sortedBy { it.first }
                .joinToString("\u0001") { "${it.first}=${it.second}" }
            return "link\u0000${link.url}\u0000${link.referer}\u0000$headers"
        }
        second?.let { return "uri\u0000${it.uri}" }
        return null
    }

    @Contract(pure = true)
    fun add(item: VideoLink): VideoState {
        val key = item.dedupKey()
        if (key != null && links.any { it.dedupKey() == key }) return this
        return copy(links = links.add(item))
    }

    @JvmName("addSubtitleData")
    @Contract(pure = true)
    fun add(items: Collection<SubtitleData>): VideoState =
        inheritSortedLinksCache(copy(subtitles = subtitles.addAll(items)))

    @JvmName("setVideoSkipStamp")
    @Contract(pure = true)
    fun set(items: Collection<VideoSkipStamp>): VideoState =
        inheritSortedLinksCache(copy(stamps = items.toPersistentList()))

    @Contract(pure = true)
    fun addError(item: VideoLink): VideoState = copy(erroredLinks = erroredLinks.add(item))

    @Contract(pure = true)
    fun setError(items: Collection<VideoLink>): VideoState = copy(erroredLinks = items.toPersistentSet())
}

data class VideoLive<T>(
    val value: T,
    val instance: Int,
)

class PlayerGeneratorViewModel : ViewModel() {
    companion object {
        const val TAG = "PlayViewGen"
    }

    @Volatile
    var generator: VideoGenerator<*>? = null

    @Volatile
    var episodeIndex: Int = 0

    /**
     * The state of the video player, only modify it by modifyState to make sure observe is called,
     * and avoid concurrency issues.
     *
     * This value can be used without Synchronized or locking when reading, as all fields are immutable.
     * */
    @Volatile
    var state = VideoState(instance = 0)
        private set

    private val _currentLinks = MutableLiveData<VideoLive<Set<VideoLink>>>(null)
    val currentLinks: LiveData<VideoLive<Set<VideoLink>>> = _currentLinks

    private val _currentSubtitles = MutableLiveData<VideoLive<Set<SubtitleData>>>(null)
    val currentSubtitles: LiveData<VideoLive<Set<SubtitleData>>> = _currentSubtitles

    private val _loadingLinks = MutableLiveData<VideoLive<Resource<Unit>>>()
    val loadingLinks: LiveData<VideoLive<Resource<Unit>>> = _loadingLinks

    private val _currentStamps = MutableLiveData<VideoLive<List<VideoSkipStamp>>>(null)
    val currentStamps: LiveData<VideoLive<List<VideoSkipStamp>>> = _currentStamps

    /**
     * Modifies the `state` variable safely, and with the correct observe behavior.
     *
     * Synchronized to avoid concurrency issues, and make this operation atomic.
     * Otherwise, one update may be lost if they are done in parallel.
     * */
    @Synchronized
    fun modifyState(op: VideoState.() -> VideoState) {
        val oldState = state
        state = op.invoke(oldState)

        /** New instance, always push state */
        if (state.instance != oldState.instance) {
            _currentSubtitles.postValue(VideoLive(state.subtitles, state.instance))
            _currentStamps.postValue(VideoLive(state.stamps, state.instance))
            _currentLinks.postValue(VideoLive(state.links, state.instance))
            _loadingLinks.postValue(VideoLive(state.loading, state.instance))
            return
        }

        /**
         * Only post the changed values, this makes sure we do not invoke the "observe"
         *
         * We do this by "Referential equality" https://kotlinlang.org/docs/equality.html#referential-equality
         * to avoid comparing the entire set or list as "Persistent" classes will hold the same reference if they are unchanged.
         * */
        if (state.links !== oldState.links)
            _currentLinks.postValue(VideoLive(state.links, state.instance))
        if (state.stamps !== oldState.stamps)
            _currentStamps.postValue(VideoLive(state.stamps, state.instance))
        if (state.subtitles !== oldState.subtitles)
            _currentSubtitles.postValue(VideoLive(state.subtitles, state.instance))

        /** Normal equality here as it is not a collection */
        if (state.loading != oldState.loading)
            _loadingLinks.postValue(VideoLive(state.loading, state.instance))
    }

    private val _currentSubtitleYear = MutableLiveData<Int?>(null)
    val currentSubtitleYear: LiveData<Int?> = _currentSubtitleYear

    /**
     * Save the Episode ID to prevent starting multiple link loading Jobs when preloading links.
     */
    private var currentLoadingEpisodeId: Int? = null

    var forceClearCache = false

    fun setSubtitleYear(year: Int?) {
        _currentSubtitleYear.postValue(year)
    }

    fun loadLinksPrev() {
        Log.i(TAG, "loadLinksPrev")
        if (generator?.hasPrev(episodeIndex) == true) {
            // Was += 1, a copy of loadLinksNext: "previous episode"
            // loaded the NEXT episode (audit sesi 15 #18).
            episodeIndex -= 1
            loadLinks()
        }
    }

    fun loadLinksNext() {
        Log.i(TAG, "loadLinksNext")
        if (generator?.hasNext(episodeIndex) == true) {
            episodeIndex += 1
            loadLinks()
        }
    }

    fun hasNextEpisode(): Boolean? {
        return generator?.hasNext(episodeIndex)
    }

    fun hasPrevEpisode(): Boolean? {
        return generator?.hasPrev(episodeIndex)
    }

    fun preLoadNextLinks() {
        // Audit-26 #35: capture generator+index at call time; the
        // launched job used to re-read both, so an episode switch
        // before it ran preloaded the wrong episode.
        val gen = generator
        val index = episodeIndex
        val id = gen?.getId(index)
        // Do not preload if already loading
        if (id == currentLoadingEpisodeId) return

        Log.i(TAG, "preLoadNextLinks")
        // Audit-7 #7: the preload gets its OWN job. It used to
        // share currentJob with loadLinks() and cancelled it —
        // preloading triggers at >=80% playback (including a
        // resume into that range) while the current episode's
        // links may still be streaming in, so the preload killed
        // the playing episode's load and its Loading state never
        // resolved.
        preloadJob?.cancel()
        currentLoadingEpisodeId = id

        preloadJob = viewModelScope.launch {
            try {
                if (gen?.hasCache == true && gen.hasNext(index) == true) {
                    safeApiCall {
                        gen?.generateLinks(
                            sourceTypes = LOADTYPE_INAPP,
                            clearCache = false,
                            callback = {},
                            subtitleCallback = {},
                            offset = index + 1
                        )
                    }
                }
            } catch (t: CancellationException) {
                // Audit-13 #22: preload is cancelled on every
                // episode switch by design (loadLinks cancels
                // preloadJob) — the Throwable catch logged a
                // fake "ApiError" stack trace every time.
                throw t
            } catch (t: Throwable) {
                logError(t)
            } finally {
                if (currentLoadingEpisodeId == id) {
                    currentLoadingEpisodeId = null
                }
            }
        }
    }

    fun loadThisEpisode(index: Int) {
        episodeIndex = index
        loadLinks()
    }

    fun attachGenerator(newGenerator: VideoGenerator<*>, index: Int) {
        Log.i(TAG, "attachGenerator with generator=$newGenerator and index=$index")
        // Audit-23 #22: the ViewModel survives view recreation
        // in the back stack, but onBindingCreated re-attaches
        // with the launch index from arguments (savedInstanceState
        // is not always populated for back-stack transactions).
        // Re-attaching the SAME generator must keep the current
        // episode — otherwise "next" after returning jumped
        // back to the session's first episode.
        if (generator !== newGenerator) {
            episodeIndex = index
        }
        generator = newGenerator
    }

    /**
     * If duplicate nothing will happen
     * */
    fun addSubtitles(file: Set<SubtitleData>) {
        val validFile = file.filter(::isValidSubtitle)
        if (validFile.isNotEmpty())
            modifyState {
                add(validFile)
            }
    }

    private var currentJob: Job? = null

    // Audit-7 #7: background preload of the next episode; kept
    // separate from currentJob so it can never cancel the load
    // of the episode actually being watched.
    private var preloadJob: Job? = null
    private var currentStampJob: Job? = null

    fun loadStamps(duration: Long) {
        // Audit-13 #8: capture the generation state HERE, at
        // call time — it used to be read inside the detached
        // ioSafe coroutine, so a job starting late read the
        // NEW episode's state, computed its stamps with the
        // OLD duration, and the id guard compared new-vs-new
        // and always passed. The previous stamp job was also
        // never cancelled anywhere; cancel it before replacing.
        val genState = state.generatorState ?: return
        val meta = genState.meta
        val page = genState.response
        // Audit-26 #35: guard on the state generation, not the
        // episode id — reloading the SAME episode keeps the id,
        // so an id guard lets stale stamps/links land.
        val loadInstance = state.instance
        if (page == null || meta !is ResultEpisode) {
            return
        }
        currentStampJob?.cancel()
        // Audit-14 #16: this was ioSafe — a detached scope the
        // ViewModel cannot cancel (the file has no onCleared),
        // so leaving the player mid-fetch let the network call
        // and the state write run against a dead ViewModel.
        // viewModelScope dies with the ViewModel, like the
        // other jobs in this file.
        currentStampJob = viewModelScope.launchSafe {
            val stamps = SkipAPI.videoStamps(
                page,
                meta,
                duration,
                hasNextEpisode() ?: false
            )

            /** Avoid adding stamps to the wrong video */
            modifyState {
                if (instance != loadInstance) {
                    this
                } else {
                    set(stamps)
                }
            }
        }
    }

    var langFilterList = listOf<String>()
    var filterSubByLang = false

    fun isValidSubtitle(subtitle: SubtitleData): Boolean {
        if (langFilterList.isEmpty() || !filterSubByLang) {
            return true
        }

        /** Only filter out subtitles fetched online */
        if (subtitle.origin != SubtitleOrigin.URL) {
            return true
        }

        // Audit-25 #26: langFilterList holds language tags.
        // Matching only the English name inside originalName
        // dropped e.g. Indonesian subtitles named "Bahasa
        // Indonesia" (English name "Indonesian") and ignored
        // languageCode entirely. Match the code first, then
        // English, localized and native names.
        fun normalizeTag(tag: String?): String? =
            tag?.trim()?.lowercase()?.replace('_', '-')
                ?.substringBefore('-')
                ?.let { if (it == "in") "id" else it }
                ?.takeIf { it.isNotEmpty() }

        val subtitleTag = normalizeTag(subtitle.getIETF_tag())
            ?: normalizeTag(subtitle.languageCode)
        return langFilterList.any { lang ->
            val filterTag = normalizeTag(lang)
            (subtitleTag != null && subtitleTag == filterTag) ||
                listOfNotNull(
                    SubtitleHelper.fromTagToEnglishLanguageName(lang),
                    SubtitleHelper.fromTagToLanguageName(lang),
                    SubtitleHelper.fromTagToLanguageName(lang, localizedTo = lang),
                ).any { name ->
                    name.isNotBlank() &&
                        subtitle.originalName.contains(name, ignoreCase = true)
                }
        }
    }

    fun loadLinks(sourceTypes: Set<ExtractorLinkType> = LOADTYPE_INAPP) {
        Log.i(TAG, "loadLinks with generator=$generator and index=$episodeIndex")
        currentJob?.cancel()
        // Audit-7 #7: a preload in flight belongs to the
        // previous position; a fresh load supersedes it.
        preloadJob?.cancel()
        val index = episodeIndex
        // Audit-18 #3: generation id for THIS load, captured
        // at call time like loadStamps does (Audit-13 #8).
        // The link callbacks below checked only isActive —
        // a check-then-act race — so an extension callback
        // slipping through at cancellation could write the
        // PREVIOUS episode's links into the new state.
        val gen = generator
        val loadId = gen?.getId(index)
        var loadInstance = -1

        // Clear old data and reset the state
        modifyState {
            loadInstance = instance + 1
            VideoState(
                loading = Resource.Loading(),
                generatorState = gen?.let { gen ->
                    GeneratorState(
                        meta = gen.videos.getOrNull(index),
                        nextMeta = gen.videos.getOrNull(index + 1),
                        id = loadId,
                        response = (gen as? RepoLinkGenerator)?.page,
                        index = index,
                        allMeta = gen.videos
                    )
                },
                instance = instance + 1
            )
        }

        currentJob = viewModelScope.launchSafe {
            // Load more data
            val loadingState = safeApiCall {
                gen?.generateLinks(
                    sourceTypes = sourceTypes,
                    clearCache = forceClearCache,
                    callback = { link ->
                        if (isActive)
                            modifyState {
                                // Audit-26 #35: check the generation
                                // INSIDE the synchronized modify —
                                // the old id check outside raced a
                                // same-episode reload.
                                if (instance != loadInstance) this else add(link)
                            }
                    },
                    offset = index,
                    subtitleCallback = { link ->
                        if (isActive && isValidSubtitle(link))
                            modifyState {
                                if (instance != loadInstance) this else add(link)
                            }
                    })
                Unit
            }

            if (!isActive) {
                return@launchSafe
            }

            /** Only mark as success if we have not skipped loading */
            modifyState {
                if (!isActive || instance != loadInstance) {
                    this
                } else {
                    when (loading) {
                        is Resource.Loading -> copy(loading = loadingState)
                        else -> this
                    }
                }
            }
        }
    }
}