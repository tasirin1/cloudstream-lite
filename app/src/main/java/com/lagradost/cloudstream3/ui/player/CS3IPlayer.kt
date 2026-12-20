@file:Suppress("DEPRECATION")

package com.lagradost.cloudstream3.ui.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.util.Log
import android.util.Rational
import android.widget.FrameLayout
import androidx.annotation.AnyThread
import androidx.annotation.MainThread
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.C.TIME_UNSET
import androidx.media3.common.C.TRACK_TYPE_AUDIO
import androidx.media3.common.C.TRACK_TYPE_TEXT
import androidx.media3.common.C.TRACK_TYPE_VIDEO
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
// import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.cronet.CronetDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer.STATE_ENABLED
import androidx.media3.exoplayer.Renderer.STATE_STARTED
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.ConcatenatingMediaSource
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.TrackSelector
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.ui.SubtitleView
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.AudioFile
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.InternalAPI
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.debugAssert
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.network.buildDefaultClient
import com.lagradost.cloudstream3.network.isPublicHttpUrlInternal
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.ui.player.CustomDecoder.Companion.fixSubtitleAlignment
import com.lagradost.cloudstream3.ui.player.live.LiveHelper
import com.lagradost.cloudstream3.ui.player.live.PREFERRED_LIVE_OFFSET
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.subtitles.SaveCaptionStyle
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion.applyStyle
import com.lagradost.cloudstream3.utils.AppContextUtils.isUsingMobileData
import com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID
import com.lagradost.cloudstream3.utils.Coroutines.runOnMainThread
import com.lagradost.cloudstream3.utils.DataStoreHelper.currentAccount
import com.lagradost.cloudstream3.utils.DrmExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.PLAYREADY_DRM_UUID
import com.lagradost.cloudstream3.utils.SubtitleHelper.fromTagToLanguageName
import com.lagradost.cloudstream3.utils.WIDEVINE_DRM_UUID
import com.lagradost.cloudstream3.utils.videoskip.VideoSkipStamp
import com.lagradost.cloudstream4.AppSettings
import okhttp3.Interceptor
import org.chromium.net.CronetEngine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.uuid.toJavaUuid

const val TAG = "CS3ExoPlayer"
const val PREFERRED_AUDIO_LANGUAGE_KEY = "preferred_audio_language"

/** toleranceBeforeUs – The maximum time that the actual position seeked to may precede the
 * requested seek position, in microseconds. Must be non-negative. */
const val toleranceBeforeUs = 300_000L

/**
 * toleranceAfterUs – The maximum time that the actual position seeked to may exceed the requested
 * seek position, in microseconds. Must be non-negative.
 */
const val toleranceAfterUs = 300_000L

// Audit-28 #2: second-order player requests (HLS/DASH
// segments, keys, init sections, audio/subtitle tracks,
// DRM license POSTs) are initial requests as far as the
// OkHttp redirect guard is concerned — their origin tag
// is the LAN host itself, so it lets them through. When
// the link the user chose is public, every request the
// player spawns from it must stay public; a deliberately
// LAN-hosted link keeps its LAN access. data: URIs never
// touch the network and stay allowed.
@OptIn(UnstableApi::class, InternalAPI::class)
private class PublicOriginGuardedDataSource(
    private val delegate: HttpDataSource,
    private val originPublic: Boolean,
) : HttpDataSource by delegate {
    override fun open(dataSpec: DataSpec): Long {
        if (originPublic) {
            val scheme = dataSpec.uri.scheme?.lowercase()
            val allowed = when (scheme) {
                "http", "https" ->
                    isPublicHttpUrlInternal(dataSpec.uri.toString())
                "data" -> true
                else -> false
            }
            if (!allowed) {
                throw IOException(
                    "Player request from a public link to a " +
                        "non-public host blocked: " +
                        dataSpec.uri.host
                )
            }
        }
        return delegate.open(dataSpec)
    }
}

@OptIn(UnstableApi::class)
private class PublicOriginGuardedDataSourceFactory(
    private val delegate: HttpDataSource.Factory,
    private val originPublic: Boolean,
) : HttpDataSource.Factory {
    override fun createDataSource(): HttpDataSource =
        PublicOriginGuardedDataSource(
            delegate.createDataSource(), originPublic
        )

    override fun setDefaultRequestProperties(
        defaultRequestProperties: Map<String, String>
    ): HttpDataSource.Factory {
        delegate.setDefaultRequestProperties(defaultRequestProperties)
        return this
    }
}

private fun HttpDataSource.Factory.guardedForPublicOrigin(
    originPublic: Boolean,
): HttpDataSource.Factory =
    if (originPublic) {
        PublicOriginGuardedDataSourceFactory(this, true)
    } else {
        this
    }

@OptIn(UnstableApi::class)
class CS3IPlayer : IPlayer {
    private var playerListener: Player.Listener? = null

    // Audit-5 #25: per-instance subtitle state (was companion —
    // see the note at the old declaration site).
    private var currentSubtitleDecoder: CustomSubtitleDecoderFactory? = null
    private var currentTextRenderer: TextRenderer? = null

    // Audit-5 #24: the one-shot Play-from-IDLE resume listener,
    // kept so a new Play can replace (not stack) a previous one
    // whose STATE_READY never arrived.
    private var idleResumeListener: Player.Listener? = null
    private var isPlaying = false
    private var exoPlayer: ExoPlayer? = null
        set(value) {
            // If the old value is not null then the player has not been properly released.
            debugAssert(
                { field != null && value != null },
                { "Previous player instance should be released!" })
            field = value
        }

    // Audit-7 #9: the DRM session manager built for the current
    // DASH load. It holds native MediaDrm sessions (very scarce
    // on API 23) and was previously dropped on the floor per
    // load — never released — so repeated DRM playback could
    // exhaust the session pool until an app restart.
    private var drmSessionManager: DefaultDrmSessionManager? = null

    private fun trackDrmSessionManager(manager: DefaultDrmSessionManager) {
        drmSessionManager?.release()
        drmSessionManager = manager
    }

    var cacheSize = 0L
    var simpleCacheSize = 0L
    var videoBufferMs = 0L

    val imageGenerator = IPreviewGenerator.new()

    private val seekActionTime = 30000L
    private val isMediaSeekable
        get() = exoPlayer?.let {
            it.isCommandAvailable(Player.COMMAND_GET_CURRENT_MEDIA_ITEM) && it.isCurrentMediaItemSeekable
        } ?: false

    // Audit-3 #3: the process-wide HttpsURLConnection TLS
    // relaxation that used to live here is GONE. Online playback
    // never used it (OkHttp baseClient is verified; Cronet has its
    // own stack); the only consumer was the offline source's HTTP
    // fallback, which now gets its own scoped insecure client in
    // createOfflineSource(). Nothing process-wide is trust-all
    // anymore, during playback or otherwise.

    private var playBackSpeed: Float = 1.0f

    /**
     * Shared compressor instance — only created when the setting is enabled.
     * When disabled, this stays null and the audio pipeline is completely
     * unmodified (no custom AudioProcessor, no custom AudioSink at all).
     */
    var compressor: DynamicRangeCompressor? = null
        private set

    private var lastMuteVolume: Float = 1.0f

    private var currentLink: ExtractorLink? = null
    private var currentDownloadedFile: ExtractorUri? = null
    private var hasUsedFirstRender = false

    private var currentWindow: Int = 0
    private var playbackPosition: Long = 0

    // Audit-4 #14: budget for the automatic prepare() retries in
    // onPlayerError. Previously a persistent failure (network error
    // with a known duration, behind-live-window, stuck playlist)
    // re-prepared forever — each prepare raised the same error
    // again — draining battery/data and never surfacing an error
    // to the user. Now: at most AUTO_RETRY_MAX retries per
    // AUTO_RETRY_WINDOW_MS window; past the budget the error is
    // surfaced like any other. Audit-28 #5: STATE_READY must NOT
    // refill the budget — a flapping stream (READY, error,
    // prepare, READY, ...) looped forever that way. The window
    // expiry in consumeAutoRetry is the only refill.
    private var autoRetryCount = 0
    private var autoRetryWindowStartMs = 0L

    private fun consumeAutoRetry(): Boolean {
        val now = System.currentTimeMillis()
        if (now - autoRetryWindowStartMs > AUTO_RETRY_WINDOW_MS) {
            autoRetryWindowStartMs = now
            autoRetryCount = 0
        }
        autoRetryCount++
        return autoRetryCount <= AUTO_RETRY_MAX
    }

    private val subtitleHelper = PlayerSubtitleHelper()

    /** If we want to play the audio only in the background when the app is not open */
    private var isAudioOnlyBackground = false

    /**
     * This is a way to combine the MediaItem and its duration for the concatenating MediaSource.
     * @param durationUs does not matter if only one slice is present, since it will not concatenate
     * */
    data class MediaItemSlice(
        val mediaItem: MediaItem,
        val durationUs: Long,
        val drm: DrmMetadata? = null
    )

    data class DrmMetadata(
        val kid: String? = null,
        val key: String? = null,
        val uuid: UUID,
        val kty: String? = null,
        val licenseUrl: String? = null,
        val keyRequestParameters: HashMap<String, String>,
    )

    override fun getDuration(): Long? = exoPlayer?.duration
    override fun getPosition(): Long? = exoPlayer?.currentPosition
    override fun getIsPlaying(): Boolean = isPlaying
    override fun getPlaybackSpeed(): Float = playBackSpeed

    /**
     * Tracks reported to be used by exoplayer, since sometimes it has a mind of it's own when selecting subs.
     * String = id (without exoplayer track number)
     * Boolean = if it's active
     * */
    private var playerSelectedSubtitleTracks = listOf<Pair<String, Boolean>>()
    private var requestedListeningPercentages: List<Int>? = null

    private var eventHandler: ((PlayerEvent) -> Unit)? = null

    @AnyThread
    fun event(event: PlayerEvent) {
        // Ensure that all work is done on the main thread.
        if (Looper.getMainLooper().isCurrentThread) {
            eventHandler?.invoke(event)
        } else runOnMainThread {
            eventHandler?.invoke(event)
        }
    }

    /**
     * As initCallbacks and releaseCallbacks must always be done,
     * we use this to say that the player is in use.
     * */
    // Audit-27: CAS, not check-then-set — initCallbacks is
    // @AnyThread, so two threads could both count this
    // player (or both release it) and skew activePlayers.
    private val isPlayerActive =
        java.util.concurrent.atomic.AtomicBoolean(false)

    override fun releaseCallbacks() {
        eventHandler = null
        if (isPlayerActive.compareAndSet(true, false)) {
            activePlayers.decrementAndGet()
            releaseCronetEngine()
        }
    }

    @AnyThread
    override fun initCallbacks(
        @MainThread eventHandler: ((PlayerEvent) -> Unit),
        requestedListeningPercentages: List<Int>?,
    ) {
        this.requestedListeningPercentages = requestedListeningPercentages
        this.eventHandler = eventHandler
        if (isPlayerActive.compareAndSet(false, true)) {
            activePlayers.incrementAndGet()
        }
    }

    fun String.stripTrackId(): String {
        // Audit-4 #23: the Regex used to be compiled on every
        // call (this runs per subtitle/audio track per load).
        return this.replace(TRACK_ID_PREFIX_REGEX, "")
    }

    fun initSubtitles(subView: SubtitleView?, subHolder: FrameLayout?, style: SaveCaptionStyle?) {
        subtitleHelper.initSubtitles(subView, subHolder, style)
    }

    override fun getPreview(fraction: Float): Bitmap? {
        return imageGenerator.getPreviewImage(fraction)
    }

    override fun hasPreview(): Boolean {
        // No previews on livestreams because the previews get outdated
        if (exoPlayer?.isCurrentMediaItemDynamic == true) {
            return false
        }
        return imageGenerator.hasPreview()
    }

    override fun loadPlayer(
        context: Context,
        sameEpisode: Boolean,
        link: ExtractorLink?,
        data: ExtractorUri?,
        startPosition: Long?,
        subtitles: Set<SubtitleData>,
        subtitle: SubtitleData?,
        autoPlay: Boolean?,
        preview: Boolean,
    ) {
        Log.i(TAG, "loadPlayer")
        if (sameEpisode) {
            saveData()
        } else {
            currentSubtitles = subtitle
            playbackPosition = 0
            // Audit-19 #4: the window index too — a stale
            // index >= 1 from a playlist episode made the
            // initial seekTo throw for a single-file episode.
            currentWindow = 0
        }

        startPosition?.let {
            playbackPosition = it
        }

        // Audit-20 #3: the `subtitles` parameter was never
        // used — sources were built from the helper, which
        // is filled asynchronously by a LiveData observer,
        // so on the auto-skip path a link could win before
        // the subtitles arrived and the initial build missed
        // them (a forced reload followed). Seed the helper
        // from the caller's authoritative set first.
        if (subtitles.isNotEmpty()) setActiveSubtitles(subtitles)

        // we want autoplay because of TV and UX
        isPlaying = autoPlay ?: isPlaying

        // release the current exoplayer and cache
        releasePlayer()

        if (link != null) {
            // only video support atm
            (imageGenerator as? PreviewGenerator)?.let { gen ->
                if (preview) {
                    gen.load(link, sameEpisode)
                } else {
                    gen.clear(sameEpisode)
                }
            }

            loadOnlinePlayer(context, link)
            reapplyTimeStampsIfSameEpisode(sameEpisode)
        } else if (data != null) {
            (imageGenerator as? PreviewGenerator)?.let { gen ->
                if (preview) {
                    gen.load(context, data, sameEpisode)
                } else {
                    gen.clear(sameEpisode)
                }
            }
            loadOfflinePlayer(context, data)
            reapplyTimeStampsIfSameEpisode(sameEpisode)
        } else {
            throw IllegalArgumentException("Requires link or uri")
        }

    }

    override fun setActiveSubtitles(subtitles: Set<SubtitleData>) {
        Log.i(TAG, "setActiveSubtitles ${subtitles.size}")
        subtitleHelper.setAllSubtitles(subtitles)
    }

    private var currentSubtitles: SubtitleData? = null

    private fun List<Tracks.Group>.getTrack(id: String?): Pair<TrackGroup, Int>? {
        if (id == null) return null
        // This beast of an expression does:
        // 1. Filter all audio tracks
        // 2. Get all formats in said audio tacks
        // 3. Gets all ids of the formats
        // 4. Filters to find the first audio track with the same id as the audio track we are looking for
        // 5. Returns the media group and the index of the audio track in the group
        return this.firstNotNullOfOrNull { group ->
            (0 until group.mediaTrackGroup.length).map {
                group.getTrackFormat(it) to it
            }.firstOrNull {
                // The format id system is "trackNumber:trackID"
                // The track number is not generated by us so we filter it out
                it.first.id?.stripTrackId() == id
            }
                ?.let { group.mediaTrackGroup to it.second }
        }
    }

    override fun setMaxVideoSize(width: Int, height: Int, id: String?) {
        if (id != null) {
            val videoTrack =
                exoPlayer?.currentTracks?.groups?.filter { it.type == TRACK_TYPE_VIDEO }
                    ?.getTrack(id)

            if (videoTrack != null) {
                exoPlayer?.trackSelectionParameters = exoPlayer?.trackSelectionParameters
                    ?.buildUpon()
                    ?.setOverrideForType(
                        TrackSelectionOverride(
                            videoTrack.first,
                            videoTrack.second
                        )
                    )
                    ?.build()
                    ?: return
                return
            }
        }

        exoPlayer?.trackSelectionParameters = exoPlayer?.trackSelectionParameters
            ?.buildUpon()
            ?.setMaxVideoSize(width, height)
            ?.build()
            ?: return
    }

    override fun setPreferredAudioTrack(trackLanguage: String?, id: String?, formatIndex: Int?) {
        preferredAudioTrackLanguage = trackLanguage
        id?.let { trackId ->
            // Audit-28 #3: the override index must be the track's
            // index inside ITS group. Trusting the caller's
            // formatIndex (or defaulting to 0) selected a
            // different track whenever the id sat deeper in the
            // group or the caller's index was stale.
            exoPlayer?.currentTracks?.groups
                ?.filter { it.type == TRACK_TYPE_AUDIO }
                ?.firstNotNullOfOrNull { group ->
                    group.getFormats()
                        .firstOrNull { (format, index) ->
                            format.id == trackId &&
                                (formatIndex == null || index == formatIndex ||
                                    group.getFormats().count { it.first.id == trackId } == 1)
                        }
                        ?.let { (_, index) -> group to index }
                }
                ?.let { (group, trackFormatIndex) ->
                    exoPlayer?.trackSelectionParameters
                        ?.buildUpon()
                        ?.setOverrideForType(
                            TrackSelectionOverride(
                                group.mediaTrackGroup,
                                trackFormatIndex
                            )
                        )
                        ?.build()
                }
                ?.let { newParams ->
                    exoPlayer?.trackSelectionParameters = newParams
                    return
                }
        }
        // Fallback to language-based selection
        exoPlayer?.trackSelectionParameters = exoPlayer?.trackSelectionParameters
            ?.buildUpon()
            ?.setPreferredAudioLanguage(trackLanguage)
            ?.build() ?: return
    }

    /**
     * Gets all supported formats in a list
     * */
    private fun List<Tracks.Group>.getFormats(): List<Pair<Format, Int>> {
        return this.flatMap {
            it.getFormats()
        }
    }

    private fun Tracks.Group.getFormats(): List<Pair<Format, Int>> {
        return (0 until this.mediaTrackGroup.length).mapNotNull { i ->
            // Audit-14 #23: isSupported is the GROUP-level flag
            // (true only when every track is supported), so one
            // exotic-codec track hid the whole group from track
            // selection. Ask per track.
            if (this.isTrackSupported(i))
                this.mediaTrackGroup.getFormat(i) to i
            else null
        }
    }

    private fun Format.toAudioTrack(formatIndex: Int?): AudioTrack {
        return AudioTrack(
            this.id,
            this.label,
            this.language,
            this.sampleMimeType,
            this.channelCount,
            formatIndex ?: 0,
        )
    }

    private fun Format.toSubtitleTrack(): TextTrack {
        return TextTrack(
            this.id?.stripTrackId(),
            this.label,
            this.language,
            this.sampleMimeType,
        )
    }

    private fun Format.toVideoTrack(): VideoTrack {
        return VideoTrack(
            this.id?.stripTrackId(),
            this.label,
            this.language,
            this.width,
            this.height,
            this.sampleMimeType
        )
    }

    override fun getVideoTracks(): CurrentTracks {
        val allTrackGroups = exoPlayer?.currentTracks?.groups ?: emptyList()
        val videoTracks = allTrackGroups.filter { it.type == TRACK_TYPE_VIDEO }
            .getFormats()
            .map { it.first.toVideoTrack() }
        var currentAudioTrack: AudioTrack? = null
        val audioTracks = allTrackGroups.filter { it.type == TRACK_TYPE_AUDIO }
            .flatMap { group ->
                group.getFormats().map { (format, formatIndex) ->
                    val audioTrack = format.toAudioTrack(formatIndex)
                    if (group.isTrackSelected(formatIndex)) {
                        currentAudioTrack = audioTrack
                    }
                    audioTrack
                }
            }
        val textTracks = allTrackGroups.filter { it.type == TRACK_TYPE_TEXT }
            .getFormats()
            .map { it.first.toSubtitleTrack() }
        val currentTextTracks = textTracks.filter { track ->
            playerSelectedSubtitleTracks.any { it.second && it.first == track.id }
        }
        return CurrentTracks(
            exoPlayer?.videoFormat?.toVideoTrack(),
            currentAudioTrack,
            currentTextTracks,
            videoTracks,
            audioTracks,
            textTracks
        )
    }

    /**
     * @return True if the player should be reloaded
     * */
    override fun setPreferredSubtitles(subtitle: SubtitleData?): Boolean {
        Log.i(TAG, "setPreferredSubtitles init ${subtitle?.name}")
        currentSubtitles = subtitle
        val trackSelector = exoPlayer?.trackSelector as? DefaultTrackSelector ?: return false
        // Disable subtitles if null
        if (subtitle == null) {
            trackSelector.setParameters(
                trackSelector.buildUponParameters()
                    .setTrackTypeDisabled(TRACK_TYPE_TEXT, true)
                    .clearOverridesOfType(TRACK_TYPE_TEXT)
            )
            return false
        }
        // Handle subtitle based on status
        when (subtitleHelper.subtitleStatus(subtitle)) {
            SubtitleStatus.REQUIRES_RELOAD -> {
                Log.i(TAG, "setPreferredSubtitles REQUIRES_RELOAD")
                return true
            }

            SubtitleStatus.NOT_FOUND -> {
                Log.i(TAG, "setPreferredSubtitles NOT_FOUND")
                return true
            }

            SubtitleStatus.IS_ACTIVE -> {
                Log.i(TAG, "setPreferredSubtitles IS_ACTIVE")
                exoPlayer?.currentTracks?.groups
                    ?.filter { it.type == TRACK_TYPE_TEXT }
                    ?.getTrack(subtitle.getId())
                    ?.let { (trackGroup, trackIndex) ->
                        trackSelector.setParameters(
                            trackSelector.buildUponParameters()
                                .setTrackTypeDisabled(TRACK_TYPE_TEXT, false)
                                .setOverrideForType(TrackSelectionOverride(trackGroup, trackIndex))
                        )
                    }
                return false
            }
        }
    }

    private var currentSubtitleOffset: Long = 0

    override fun setSubtitleOffset(offset: Long) {
        currentSubtitleOffset = offset
        CustomDecoder.subtitleOffset = offset
        if (currentTextRenderer?.state == STATE_ENABLED || currentTextRenderer?.state == STATE_STARTED) {
            exoPlayer?.currentPosition?.also { pos ->
                // This seems to properly refresh all subtitles
                // It needs to be done as all subtitle cues with timings are pre-processed
                currentTextRenderer?.resetPosition(pos, false)
            }
        }
    }

    override fun getSubtitleOffset(): Long {
        return currentSubtitleOffset
    }

    override fun getSubtitleCues(): List<SubtitleCue> {
        return currentSubtitleDecoder?.getSubtitleCues() ?: emptyList()
    }

    override fun getCurrentPreferredSubtitle(): SubtitleData? {
        return subtitleHelper.getAllSubtitles().firstOrNull { sub ->
            playerSelectedSubtitleTracks.any { (id, isSelected) ->
                isSelected && sub.getId() == id
            }
        }
    }

    override fun getAspectRatio(): Rational? {
        return exoPlayer?.videoFormat?.let { format ->
            // Audit-26 #89: width/height can be 0/NO_VALUE before
            // the first frame; Rational(w, 0) is NaN downstream.
            if (format.width <= 0 || format.height <= 0) null
            else Rational(format.width, format.height)
        }
    }

    override fun updateSubtitleStyle(style: SaveCaptionStyle) {
        subtitleHelper.setSubStyle(style)
    }

    override fun saveData() {
        Log.i(TAG, "saveData")
        updatedTime()

        exoPlayer?.let { exo ->
            playbackPosition = exo.currentPosition
            currentWindow = exo.currentMediaItemIndex
            // Audit-28 #7: keep the play INTENT. exo.isPlaying
            // is false while buffering, so a reload during
            // buffering came back paused (which callers then
            // "fixed" with a forced Play that also unpaused
            // deliberately-paused video).
            isPlaying = exo.playWhenReady
        }
    }

    private fun releasePlayer(saveTime: Boolean = true) {
        Log.i(TAG, "releasePlayer")
        if (saveTime)
            updatedTime()

        currentTextRenderer = null
        currentSubtitleDecoder = null

        // Audit sesi 15 #19: unregisterPlayer existed but was never
        // called, so every registered player kept its LiveManager and
        // listener in LiveHelper for the process lifetime.
        LiveHelper.unregisterPlayer(exoPlayer)

        exoPlayer?.apply {
            playWhenReady = false

            // This may look weird, however on some TV devices the audio does not stop playing
            // so this may fix it?
            try {
                pause()
            } catch (t: Throwable) {
                // No documented exception, but just to be extra safe
                logError(t)
            }
            playerListener?.let {
                removeListener(it)
                playerListener = null
            }
            // Audit-7 #29: the IDLE-resume listener was the one
            // listener releasePlayer never removed (the Audit-5
            // #24 replacement logic only covers installing the
            // next one). It captures the old session's seek
            // position; remove and clear it with the rest.
            idleResumeListener?.let {
                removeListener(it)
                idleResumeListener = null
            }
            stop()
            release()
        }
        //simpleCache?.release()

        exoPlayer = null
        // Audit-7 #9: hand the native DRM sessions back.
        drmSessionManager?.release()
        drmSessionManager = null
        // Audit-7 #28: no timestamp messages outlive the player.
        cancelTimestampMessages()
        // Audit-17 #3: nor do the percentage messages.
        cancelListeningPercentageMessages()
        event(PlayerAttachedEvent(null))
        //simpleCache = null
    }

    override fun onStop() {
        Log.i(TAG, "onStop")

        saveData()
        if (!isAudioOnlyBackground) {
            handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Player)
        }
        //releasePlayer()
    }

    override fun onPause() {
        Log.i(TAG, "onPause")
        saveData()
        if (!isAudioOnlyBackground) {
            handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Player)
        }
        //releasePlayer()
    }

    override fun onResume(context: Context) {
        isAudioOnlyBackground = false
        if (exoPlayer == null)
            reloadPlayer(context)
    }

    override fun release() {
        imageGenerator.release()
        releasePlayer()
    }

    override fun setPlaybackSpeed(speed: Float) {
        exoPlayer?.setPlaybackSpeed(speed)
        playBackSpeed = speed
    }

    companion object {
        private const val CRONET_TIMEOUT_MS = 15_000
        // Audit-27: subtitle cue caps (see customTextOutput).
        private const val MAX_CUES_PER_FRAME = 64
        private const val MAX_CUE_LINES_PER_GROUP = 8
        private const val MAX_CUE_CHARS_PER_GROUP = 4096

        // Audit-4 #14: see consumeAutoRetry.
        private const val AUTO_RETRY_MAX = 5
        private const val AUTO_RETRY_WINDOW_MS = 60_000L

        // Audit-4 #23: see stripTrackId.
        private val TRACK_ID_PREFIX_REGEX = Regex("""^\d+:""")

        /**
         * Single shared engine, to minimize the overhead of maintaining many as:
         * 1. Cpu time/Startup time
         * 2. Mem consumption/GC
         * 3. Disk usage, as we simply use the same folder
         * */
        // Audit-4 #50: @Volatile + cronetLock below — creation
        // used to be an unlocked check-then-build, so two
        // concurrent loads could build two engines on the same
        // cache directory (one leaked) or two executors (one
        // leaked, the exact leak Audit-3 #18 removed).
        @Volatile
        private var cronetEngine: CronetEngine? = null

        // Audit-3 #18: createVideoSource used to hand every
        // CronetDataSource a brand new single-thread executor that
        // was never shut down, leaking one thread per video load.
        // The executor is shared with the engine's lifetime instead.
        @Volatile
        private var cronetExecutor: java.util.concurrent.ExecutorService? = null

        // Audit-4 #50: guards engine/executor creation + shutdown.
        private val cronetLock = Any()

        /**
         * How many active sessions we have.
         *
         * However in reality it should never go negative or be more than 1,
         * but this makes more sense architecturally.
         * */
        // Audit-27: atomic counters — @Volatile ++/-- is a
        // read-modify-write race across player threads.
        private val activePlayers =
            java.util.concurrent.atomic.AtomicInteger(0)

        /** Unique monotonically increasing id to keep track of the last release call */
        private val cronetReleasedId =
            java.util.concurrent.atomic.AtomicInteger(0)

        fun releaseCronetEngine() {
            if (cronetEngine == null) return

            // Delayed release, as we do not want to restart it when opening trailers ect
            val id = cronetReleasedId.incrementAndGet()
            val posted = Handler(Looper.getMainLooper()).postDelayed({
                // This might get dropped, but that should be very rare
                // and should not affect it.
                releaseCronetEngineInstantly(id)
            }, 60_000) // 1min timeout before release

            // If not posted, then run instantly
            if (!posted) {
                releaseCronetEngineInstantly(id)
            }
        }

        private fun releaseCronetEngineInstantly(id: Int) {
            // We should release if and only if this was the last call, and
            // there is no active players
            if (activePlayers.get() == 0 && id == cronetReleasedId.get()) {
                // Audit-4 #50: under the same lock as creation, so
                // a shutdown cannot interleave with a build.
                synchronized(cronetLock) {
                    try {
                        cronetEngine?.shutdown()
                        cronetExecutor?.shutdown()
                        cronetExecutor = null
                    } catch (t: Throwable) {
                        logError(t)
                    } finally {
                        Log.d(TAG, "CronetEngine shutdown")
                        // Even if it fails to shutdown, the GC should take care of it
                        cronetEngine = null
                    }
                }
            }
        }

        // Audit-4 #50: double-checked get-or-create for the
        // shared executor (see cronetLock).
        private fun sharedCronetExecutor(): java.util.concurrent.ExecutorService {
            cronetExecutor?.let { return it }
            return synchronized(cronetLock) {
                cronetExecutor ?: Executors.newSingleThreadExecutor().also {
                    cronetExecutor = it
                }
            }
        }

        /**
         * Setting this variable is permanent across app sessions.
         **/
        var preferredAudioTrackLanguage: String? = null
            get() {
                // Audit-12 #2: this cache used to be
                // account-blind — the first account's language
                // was returned for every later account in the
                // process, and the player's auto-apply path then
                // WROTE it into the new account's key,
                // permanently overwriting that account's own
                // preference. Key the cache by account as well.
                if (field != null && cachedAudioLanguageAccount == currentAccount) {
                    return field
                }
                return getKey<String>(
                    "$currentAccount/$PREFERRED_AUDIO_LANGUAGE_KEY",
                    null
                )?.also {
                    field = it
                    cachedAudioLanguageAccount = currentAccount
                }
            }
            set(value) {
                setKey("$currentAccount/$PREFERRED_AUDIO_LANGUAGE_KEY", value)
                field = value
                cachedAudioLanguageAccount = currentAccount
            }

        // Audit-12 #2: the account `preferredAudioTrackLanguage`'s
        // cached field belongs to.
        private var cachedAudioLanguageAccount: String? = null

        // Audit-7 #27: @Volatile + a lock for the lazy build in
        // getCacheOrBuild — the field was plain, so two loads on
        // different threads could both see null, build two
        // SimpleCaches on the same directory, and the loser's
        // constructor exception was turned into a null that
        // OVERWROTE the healthy cache reference.
        @Volatile
        private var simpleCache: SimpleCache? = null
        private val simpleCacheLock = Any()

        // Audit-14 #54: the size the live cache was built
        // with. getCacheOrBuild used to return the first cache
        // whatever size was requested, so changing the disk
        // buffer size in settings never applied until the
        // process died.
        @Volatile
        private var builtCacheSize: Long = -1L

        private fun getCacheOrBuild(context: Context, cacheSize: Long): SimpleCache? {
            simpleCache?.let { if (builtCacheSize == cacheSize) return it }
            return synchronized(simpleCacheLock) {
                val existing = simpleCache
                if (existing != null && builtCacheSize == cacheSize) {
                    return@synchronized existing
                }
                // Audit-27: release the old cache BEFORE
                // building the replacement. Both live on the
                // same directory, so building first (Audit-15
                // #9) collided with the live cache's lock and
                // the size change silently never applied.
                // On failure clear the reference so the next
                // load retries instead of serving a released
                // cache.
                existing?.release()
                simpleCache = null
                builtCacheSize = -1L
                val built = getCache(context, cacheSize)
                if (built != null) {
                    simpleCache = built
                    builtCacheSize = cacheSize
                }
                built
            }
        }

        // Audit-4 #29: getSubSources() calls createOnlineSource
        // once per subtitle track, and each call used to build a
        // brand-new OkHttpClient (own connection pool + dispatcher
        // threads) whenever an interceptor was present. The client
        // depends only on the interceptor, so cache one per
        // interceptor instance; the per-track part (headers) lives
        // on the cheap Factory, not on the client. Weak keys let a
        // dead interceptor's client be collected. getOrPut is not
        // atomic on a synchronized map — worst case a duplicate
        // client is built once under a race and garbage-collected
        // unused (an unused client spawns no threads).
        private val interceptorClients =
            java.util.Collections.synchronizedMap(
                java.util.WeakHashMap<Interceptor, okhttp3.OkHttpClient>()
            )

        /// Create a small factory for small things, no cache, no cronet
        private fun createOnlineSource(
            headers: Map<String, String>?,
            interceptor: Interceptor?,
            originPublic: Boolean = false,
        ): HttpDataSource.Factory {
            val client = if (interceptor == null) {
                app.baseClient
            } else {
                // Audit-4 #29: see interceptorClients.
                interceptorClients.getOrPut(interceptor) {
                    app.baseClient.newBuilder()
                        .addInterceptor(interceptor)
                        .build()
                }
            }
            val source = OkHttpDataSource.Factory(client).setUserAgent(USER_AGENT)

            if (!headers.isNullOrEmpty()) {
                source.setDefaultRequestProperties(headers)
            }
            // Audit-28 #2: see PublicOriginGuardedDataSource.
            return source.guardedForPublicOrigin(originPublic)
        }

        // Audit-28 #2: a link counts as a public origin if
        // any URL it names is public (a playlist mixing a
        // public item with LAN items must not pivot).
        @OptIn(InternalAPI::class)
        private fun linkOriginIsPublic(link: ExtractorLink): Boolean {
            val urls = if (link is ExtractorLinkPlayList) {
                link.playlist.map { it.url }
            } else {
                listOf(link.url)
            }
            return urls.any { isPublicHttpUrlInternal(it) }
        }

        fun tryCreateEngine(context: Context, diskCacheSize: Long): CronetEngine? {
            // Fast case, no need to recreate it
            cronetEngine?.let {
                return it
            }

            // Audit-4 #50: double-checked under cronetLock (see
            // the field declaration); the build itself is the
            // unchanged body in createCronetEngine below.
            return synchronized(cronetLock) {
                cronetEngine?.let {
                    return@synchronized it
                }
                createCronetEngine(context, diskCacheSize)
            }
        }

        private fun createCronetEngine(context: Context, diskCacheSize: Long): CronetEngine? {
            // https://gist.github.com/ShivamKumarJha/3c8398b47053ae05112d2a8f8b5de531
            return try {
                val cacheDirectory = File(context.cacheDir, "CronetEngine")
                // Audit-5 #26: sweep trash dirs left behind by
                // Audit-4 #22 renames whose background delete never
                // finished (process death) — nothing ever revisited
                // "CronetEngine.old-*" and each engine recreation
                // could orphan another full cache copy on disk.
                context.cacheDir.listFiles()?.filter {
                    it.isDirectory && it.name.startsWith("CronetEngine.old-")
                }?.takeIf { it.isNotEmpty() }?.let { stale ->
                    Thread { stale.forEach { it.deleteRecursively() } }.start()
                }
                // Audit-4 #22: deleteRecursively() here ran
                // synchronously on the caller's thread (the main
                // thread on the load path) and could jank on a
                // large cache. Renaming is atomic and fast; the
                // old tree is deleted on a background thread.
                if (cacheDirectory.exists()) {
                    val trash = File(
                        context.cacheDir,
                        "CronetEngine.old-${System.currentTimeMillis()}"
                    )
                    if (cacheDirectory.renameTo(trash)) {
                        Thread { trash.deleteRecursively() }.start()
                    } else {
                        cacheDirectory.deleteRecursively()
                    }
                }
                if (!cacheDirectory.exists()) {
                    cacheDirectory.mkdirs()
                }
                CronetEngine.Builder(context)
                    .enableBrotli(true)
                    .enableHttp2(true)
                    .enableQuic(true)
                    .setStoragePath(cacheDirectory.absolutePath)
                    .setLibraryLoader(null)
                    .enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISK, diskCacheSize)
                    .build().also { buildEngine ->
                        Log.d(
                            TAG,
                            "Created CronetEngine with cache at ${cacheDirectory.absolutePath}"
                        )
                        cronetEngine = buildEngine
                    }
            } catch (t: Throwable) {
                logError(t)
                // Something went wrong, so we use the backup okhttp
                null
            }
        }

        private fun createVideoSource(
            link: ExtractorLink,
            engine: CronetEngine?,
            interceptor: Interceptor?,
        ): HttpDataSource.Factory {
            val userAgent = link.headers.entries.find {
                it.key.equals("User-Agent", ignoreCase = true)
            }?.value ?: USER_AGENT

            // Audit-28 #2: Cronet follows redirects inside
            // the engine, where no interceptor can veto a
            // public-to-LAN hop (the OkHttp client carries
            // PublicRedirectGuardInterceptor for exactly
            // that). Public links therefore play through
            // OkHttp; Cronet remains for deliberately
            // LAN-hosted links, whose redirects may stay
            // on the LAN.
            val originPublic = linkOriginIsPublic(link)
            val source = if (interceptor == null) {
                if (engine == null || originPublic) {
                    Log.d(TAG, "Using DefaultHttpDataSource for ${link.name} (${link.type})")
                    OkHttpDataSource.Factory(app.baseClient).setUserAgent(userAgent)
                } else {
                    Log.d(TAG, "Using CronetDataSource for ${link.name} (${link.type})")
                    CronetDataSource.Factory(
                        engine,
                        // Audit-4 #50: was an unlocked
                        // check-then-create here.
                        sharedCronetExecutor()
                    )
                        .setUserAgent(userAgent)
                        .setConnectionTimeoutMs(CRONET_TIMEOUT_MS)
                        .setReadTimeoutMs(CRONET_TIMEOUT_MS)
                        .setResetTimeoutOnRedirects(true)
                        .setHandleSetCookieRequests(true)
                }
            } else {
                Log.d(TAG, "Using OkHttpDataSource for ${link.name} (${link.type})")
                // Audit-27: reuse one client per interceptor
                // (mirror), like createOnlineSource — a fresh
                // client per load leaked pools/dispatchers.
                val client = interceptorClients.getOrPut(interceptor) {
                    app.baseClient.newBuilder()
                        .addInterceptor(interceptor)
                        .build()
                }
                OkHttpDataSource.Factory(client).setUserAgent(userAgent)
            }

            // Do no include empty referer, if the provider wants those they can use the header map.
            val refererMap =
                if (link.referer.isBlank()) emptyMap() else mapOf("referer" to link.referer)

            // These are extra headers the browser like to insert, not sure if we want to include them
            // for WIDEVINE/drm as well? Do that if someone gets 404 and creates an issue.
            val headers =
                refererMap + link.headers // Adds the headers from the provider, e.g Authorization

            return source.apply {
                setDefaultRequestProperties(headers)
            }.guardedForPublicOrigin(originPublic)
        }

        // Audit-7 #8: the offline source factory is built ONCE.
        // createOfflineSource() used to build a brand-new
        // OkHttpClient on every load — and buildDefaultClient
        // attaches a disk Cache in the shared http_cache
        // directory, so every episode change stacked another
        // live DiskLruCache on the same directory (journal
        // corruption risk) plus another connection pool and
        // dispatcher threads, none of them ever shut down. The
        // factory depends on nothing per-load, so cache it like
        // the online interceptor clients above (Audit-4 #29).
        @Volatile
        private var offlineSourceFactory: DataSource.Factory? = null
        private val offlineSourceLock = Any()

        private fun Context.createOfflineSource(): DataSource.Factory {
            offlineSourceFactory?.let { return it }
            return synchronized(offlineSourceLock) {
                offlineSourceFactory ?: run {
                    // Audit-3 #3: the HTTP fallback for offline items keeps
                    // the old bad-cert tolerance, but scoped to THIS source
                    // via its own insecure OkHttp client -- not via
                    // process-wide HttpsURLConnection defaults.
                    //
                    // Audit-4 #51: the default client also carries the
                    // user's DNS-over-HTTPS choice (Google/Cloudflare/...),
                    // whose public resolvers cannot resolve LAN or mDNS
                    // hostnames — exactly what offline/LAN sources point
                    // at. This source therefore falls back to the system
                    // resolver; IP literals were never affected either way.
                    val appContext = applicationContext
                    val offlineClient = buildDefaultClient(appContext, ignoreSSL = true)
                        .newBuilder()
                        .dns(okhttp3.Dns.SYSTEM)
                        .build()
                    val factory = DefaultDataSource.Factory(
                        appContext,
                        OkHttpDataSource.Factory(offlineClient)
                            .setUserAgent(USER_AGENT)
                    )
                    offlineSourceFactory = factory
                    factory
                }
            }
        }

        private fun getCache(context: Context, cacheSize: Long): SimpleCache? {
            return try {
                val databaseProvider = StandaloneDatabaseProvider(context)
                SimpleCache(
                    // Audit-4 #21: this used to also register the
                    // directory with MainActivity.deleteFileOnExit
                    // ("Ensures always fresh file"). That helper's
                    // consumer recursively deletes every registered
                    // path in MainActivity.onDestroy — yanking the
                    // directory from under the live, shared
                    // SimpleCache on every activity recreation, so
                    // the cache silently broke until the player was
                    // recreated. Audit-5 #2 removed the second,
                    // missed registration in MainActivity.onCreate,
                    // so the directory is now registered nowhere.
                    // The cache is shared process-wide
                    // (companion) and bounded by the evictor below;
                    // it is deliberately not release()d from any
                    // one player's lifecycle, exactly like the
                    // shared Cronet engine.
                    File(context.cacheDir, "exoplayer"),
                    LeastRecentlyUsedCacheEvictor(cacheSize),
                    databaseProvider
                )
            } catch (e: Exception) {
                logError(e)
                null
            }
        }

        private fun getMediaItemBuilder(mimeType: String):
                MediaItem.Builder {
            return MediaItem.Builder()
                //Replace needed for android 6.0.0  https://github.com/google/ExoPlayer/issues/5983
                .setMimeType(mimeType)
        }

        private fun getMediaItem(mimeType: String, uri: Uri): MediaItem {
            return getMediaItemBuilder(mimeType).setUri(uri).build()
        }

        private fun getMediaItem(mimeType: String, url: String): MediaItem {
            return getMediaItemBuilder(mimeType).setUri(url).build()
        }

        private fun getTrackSelector(context: Context, maxVideoHeight: Int?): TrackSelector {
            val trackSelector = DefaultTrackSelector(context)
            trackSelector.parameters = trackSelector.buildUponParameters()
                // This will not force higher quality videos to fail
                // but will make the m3u8 pick the correct preferred
                .setMaxVideoSize(Int.MAX_VALUE, maxVideoHeight ?: Int.MAX_VALUE)
                .setPreferredAudioLanguage(null)
                .build()
            return trackSelector
        }

        // Audit-5 #25: currentSubtitleDecoder/currentTextRenderer
        // used to be declared here in the companion — process-wide
        // state shared by every CS3IPlayer instance, so a second
        // live player overwrote the first one's decoder/renderer
        // and getSubtitleCues()/offset refresh acted on the wrong
        // player. They are instance fields now (declared at class
        // level); all readers/writers are instance code.
    }

    private fun getCurrentTimestamp(writePosition: Long? = null): VideoSkipStamp? {
        val position = writePosition ?: this@CS3IPlayer.getPosition() ?: return null
        for (lastTimeStamp in lastTimeStamps) {
            if (lastTimeStamp.timestamp.startMs <= position && (position + (toleranceBeforeUs / 1000L) + 1) < lastTimeStamp.timestamp.endMs) {
                return lastTimeStamp
            }
        }
        return null
    }

    fun updatedTime(
        writePosition: Long? = null,
        source: PlayerEventSource = PlayerEventSource.Player
    ) {
        val position = writePosition ?: exoPlayer?.currentPosition

        getCurrentTimestamp(position)?.let { timestamp ->
            event(TimestampInvokedEvent(timestamp, source))
        }

        val duration = exoPlayer?.contentDuration
        if (duration != null && position != null) {
            event(
                PositionEvent(
                    source,
                    fromMs = exoPlayer?.currentPosition ?: 0,
                    position,
                    duration
                )
            )
        }
    }

    override fun seekTime(time: Long, source: PlayerEventSource) {
        exoPlayer?.seekTime(time, source)
    }

    override fun seekTo(time: Long, source: PlayerEventSource) {
        if (isMediaSeekable) {
            updatedTime(time, source)
            exoPlayer?.seekTo(time)
        } else {
            Log.i(TAG, "Media is not seekable, we can not seek to $time")
        }
    }

    private fun ExoPlayer.seekTime(time: Long, source: PlayerEventSource) {
        if (isMediaSeekable) {
            updatedTime(currentPosition + time, source)
            seekTo(currentPosition + time)
        } else {
            Log.i(TAG, "Media is not seekable, we can not seek to $time")
        }
    }

    override fun handleEvent(event: CSPlayerEvent, source: PlayerEventSource) {
        Log.i(TAG, "handleEvent ${event.name}")
        try {
            exoPlayer?.apply {
                when (event) {
                    CSPlayerEvent.Play -> {
                        event(PlayEvent(source))
                        // If the player was stopped (e.g. notification dismissed) it lands in
                        // STATE_IDLE. A bare play() call is a no-op in that state, re-prepare and
                        // then resume to the current position once we are in STATE_READY again.
                        if (playbackState == Player.STATE_IDLE) {
                            // Audit-17 #10: resume to the SAVED
                            // position — ExoPlayer's
                            // currentPosition is 0 after stop(),
                            // so resuming from the notification
                            // always restarted from the beginning.
                            val seekPosition = playbackPosition
                            // Audit-5 #24: the listener used to
                            // remove itself only on STATE_READY —
                            // when READY never came (prepare error,
                            // another stop) it stayed registered
                            // and every Play-from-IDLE stacked
                            // another one. Replace any pending
                            // predecessor, and also self-remove on
                            // player error.
                            idleResumeListener?.let { exoPlayer?.removeListener(it) }
                            val resumeListener = object : Player.Listener {
                                private var seekApplied = false
                                override fun onPlaybackStateChanged(playbackState: Int) {
                                    if (seekApplied || playbackState != Player.STATE_READY) return
                                    seekApplied = true
                                    exoPlayer?.seekTo(currentWindow, seekPosition)
                                    exoPlayer?.removeListener(this)
                                    if (idleResumeListener === this) idleResumeListener = null
                                }

                                override fun onPlayerError(error: PlaybackException) {
                                    exoPlayer?.removeListener(this)
                                    if (idleResumeListener === this) idleResumeListener = null
                                }
                            }
                            idleResumeListener = resumeListener
                            exoPlayer?.addListener(resumeListener)
                            prepare()
                        }
                        play()
                    }

                    CSPlayerEvent.Pause -> {
                        event(PauseEvent(source))
                        pause()
                    }

                    CSPlayerEvent.ToggleMute -> {
                        if (volume <= 0) {
                            //is muted
                            volume = lastMuteVolume
                        } else {
                            // is not muted
                            lastMuteVolume = volume
                            volume = 0f
                        }
                    }

                    CSPlayerEvent.PlayPauseToggle -> {
                        // Audit-26 #89: isPlaying is false while
                        // buffering (playWhenReady=true), so the
                        // toggle sent Play instead of Pause.
                        if (playWhenReady) {
                            handleEvent(CSPlayerEvent.Pause, source)
                        } else {
                            handleEvent(CSPlayerEvent.Play, source)
                        }
                    }

                    CSPlayerEvent.SeekForward -> seekTime(seekActionTime, source)

                    CSPlayerEvent.SeekBack -> seekTime(-seekActionTime, source)

                    CSPlayerEvent.Restart -> seekTo(0, source)

                    CSPlayerEvent.NextEpisode -> event(
                        EpisodeSeekEvent(
                            offset = 1,
                            source = source
                        )
                    )

                    CSPlayerEvent.PrevEpisode -> event(
                        EpisodeSeekEvent(
                            offset = -1,
                            source = source
                        )
                    )

                    CSPlayerEvent.SkipCurrentChapter -> {
                        //val dur = this@CS3IPlayer.getDuration() ?: return@apply
                        getCurrentTimestamp()?.let { lastTimeStamp ->
                            if (lastTimeStamp.skipToNextEpisode) {
                                handleEvent(CSPlayerEvent.NextEpisode, source)
                            } else {
                                seekTo(lastTimeStamp.timestamp.endMs + 1L)
                            }
                            event(TimestampSkippedEvent(timestamp = lastTimeStamp, source = source))
                        }
                    }

                    CSPlayerEvent.PlayAsAudio -> {
                        isAudioOnlyBackground = true
                        activity?.moveTaskToBack(false)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "handleEvent error", t)
            event(ErrorEvent(t))
        }
    }

    // Audit-4 #26: eventLooperIndex used to live here — it only
    // ever fed the torrent metadata looper, which was removed
    // with the torrent engine; the counter had no readers left.

    private fun buildExoPlayer(
        context: Context,
        mediaItemSlices: List<MediaItemSlice>,
        subSources: List<SingleSampleMediaSource>,
        currentWindow: Int,
        playbackPosition: Long,
        playBackSpeed: Float,
        subtitleOffset: Long,
        cacheSize: Long,
        videoBufferMs: Long,
        onlineSource: HttpDataSource.Factory? = null,
        playWhenReady: Boolean = true,
        trackSelector: TrackSelector? = null,
        /**
         * Sets the m3u8 preferred video quality, will not force stop anything with higher quality.
         * Does not work if trackSelector is defined.
         **/
        maxVideoHeight: Int? = null,
        /** External audio tracks to merge with the video */
        audioSources: List<MediaSource> = emptyList()
    ): ExoPlayer {
        val exoPlayerBuilder =
            ExoPlayer.Builder(context)
                .setMediaSourceFactory(
                    DefaultMediaSourceFactory(context).setLiveTargetOffsetMs(
                        PREFERRED_LIVE_OFFSET
                    )
                )
                .setLivePlaybackSpeedControl(
                    DefaultLivePlaybackSpeedControl.Builder()
                        .setFallbackMaxPlaybackSpeed(1.03f)
                        .setFallbackMinPlaybackSpeed(0.97f)
                        .build()
                )
                .setRenderersFactory { eventHandler, videoRendererEventListener, audioRendererEventListener, _, metadataRendererOutput ->
                    val settingsManager = PreferenceManager.getDefaultSharedPreferences(context)
                    val current = settingsManager.getInt(
                        context.getString(R.string.software_decoding_key),
                        -1
                    )
                    val isAudioOnly = current == 3 || current == 4
                    val (isSoftwareDecodingEnabled, isSoftwareDecodingPreferred) = when (current) {
                        0 -> true to false // HW+SW, aka on but prefer hw
                        2 -> true to true // SW+HW, aka on but prefer sw
                        1 -> false to false // HW, aka off
                        3 -> true to true // HW+ but prefer sw audio
                        4 -> true to false // HW+ but prefer hw audio
                        // -1 = automatic
                        // We do not want tv to have software decoding, because of crashes
                        else -> isLayout(PHONE or EMULATOR) to false
                    }

                    // Only create the compressor when the setting is actually enabled.
                    // When it's off, `compressor` stays null and nothing about the audio
                    // pipeline is touched — same behaviour as before this feature existed.
                    val isCompressorEnabled = settingsManager.getBoolean(
                        context.getString(R.string.compressor_enabled_key),
                        false
                    )
                    compressor =
                        if (isCompressorEnabled) DynamicRangeCompressor().apply { restoreSavedSettings() } else null

                    val factory =
                        if (isAudioOnly) {
                            FixedNextRenderersFactoryWithoutVideo(context, compressor).apply {
                                setEnableDecoderFallback(true)
                                setExtensionRendererMode(
                                    if (isSoftwareDecodingPreferred)
                                        DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                                    else
                                        DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                                )
                            }
                        } else if (isSoftwareDecodingEnabled) {
                            FixedNextRenderersFactory(context, compressor).apply {
                                setEnableDecoderFallback(true)
                                setExtensionRendererMode(
                                    if (isSoftwareDecodingPreferred)
                                        DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                                    else
                                        DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                                )
                            }
                        } else {
                            val activeCompressor = compressor
                            if (activeCompressor == null) {
                                // no nextlib = EXTENSION_RENDERER_MODE_OFF, no compressor = fully default sink
                                DefaultRenderersFactory(context)
                            } else {
                                object : DefaultRenderersFactory(context) {
                                    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
                                    override fun buildAudioSink(
                                        ctx: Context,
                                        enableFloatOutput: Boolean,
                                        enableAudioTrackPlaybackParams: Boolean
                                    ) = DefaultAudioSink.Builder(ctx)
                                        .setEnableFloatOutput(enableFloatOutput)
                                        .setEnableAudioOutputPlaybackParameters(
                                            enableAudioTrackPlaybackParams
                                        )
                                        .setAudioProcessors(arrayOf<AudioProcessor>(activeCompressor))
                                        .build()
                                }
                            }
                        }

                    // Custom TextOutput to apply cue styling and rules to all subtitles
                    val customTextOutput = TextOutput { cue ->
                        // Audit-28 #2: read the style per frame, not
                        // once at renderer creation — a mid-playback
                        // style change (bold/edge/radius/alignment)
                        // used to stay stale until the next reload.
                        val style = CustomDecoder.style
                        // Do not remove filterNotNull as Java typesystem is fucked
                        // Audit-27: cap cue count — a crafted
                        // subtitle could emit thousands of cues
                        // in one frame and jank/OOM the layout.
                        val (bitmapCues, textCues) = cue.cues.toList()
                            .take(MAX_CUES_PER_FRAME)
                            .partition { it.bitmap != null }

                        val styledBitmapCues = bitmapCues.map { bitmapCue ->
                            bitmapCue
                                .buildUpon()
                                .fixSubtitleAlignment()
                                .applyStyle(style)
                                .build()
                        }

                        // Reuse memory, to avoid many allocations
                        // Audit-25 #39: dedupe on trimmed text;
                        // CharSequence/Spanned equality missed
                        // duplicates differing only in spans or
                        // surrounding whitespace.
                        val set = HashSet<String>()
                        // Audit-27: SpannableStringBuilder, not
                        // StringBuilder — merging into a plain
                        // string stripped every span (italic,
                        // colour, ruby) from the combined cue.
                        val buffer = SpannableStringBuilder()

                        // Move cues into one single one
                        // This is to prevent text overlap in vtt (and potentially other) subtitle files
                        val styledTextCues = textCues.groupBy {
                            // Audit-27: group only cues that truly
                            // share placement; line/anchors/size/
                            // alignment were ignored, merging cues
                            // meant for different screen positions.
                            listOf(
                                it.line, it.lineAnchor,
                                it.position.times(1000.0f).toInt(),
                                it.positionAnchor,
                                it.size.times(1000.0f).toInt(),
                                it.textAlignment,
                            )
                        }.mapNotNull { (_, entries) ->
                            set.clear()
                            buffer.clear()
                            var count = 0
                            var base: androidx.media3.common.text.Cue? = null
                            for (x in entries) {
                                if (count >= MAX_CUE_LINES_PER_GROUP) break
                                // Only allow non null text, otherwise we might have "a\n\nb"
                                val text = x.text ?: continue

                                // Prevent duplicate entries, this often happens when the subtitle file
                                // uses multiple text lines as outlines. Most commonly found in fansubs
                                // with fancy subtitle styling.
                                val trimmed = text.trim()
                                if (trimmed.isEmpty() || !set.add(trimmed.toString())) {
                                    continue
                                }
                                if (buffer.length + trimmed.length > MAX_CUE_CHARS_PER_GROUP) break
                                if (++count > 1) buffer.append('\n')
                                if (base == null) base = x
                                buffer.append(trimmed)
                            }

                            if (count == 0) return@mapNotNull null
                            // Audit-27: base = first entry that
                            // actually contributed text, not a
                            // skipped empty/duplicate first entry
                            // whose placement/style would win.
                            base
                                ?.buildUpon()
                                ?.setText(SpannableStringBuilder(buffer))
                                ?.fixSubtitleAlignment()
                                ?.applyStyle(style)
                                ?.build()
                        }

                        val combinedCues = styledBitmapCues + styledTextCues

                        subtitleHelper.subtitleView?.setCues(combinedCues)
                    }

                    factory.createRenderers(
                        eventHandler,
                        videoRendererEventListener,
                        audioRendererEventListener,
                        customTextOutput,
                        metadataRendererOutput
                    ).map {
                        if (it is TextRenderer) {
                            CustomDecoder.subtitleOffset = subtitleOffset
                            val decoder = CustomSubtitleDecoderFactory()

                            // @OptIn(ExperimentalApi::class)
                            val currentTextRenderer = TextRenderer(
                                customTextOutput,
                                eventHandler.looper,
                                decoder
                            ).apply {
                                // Required to make the decoder work with old subtitles
                                // Upgrade CustomSubtitleDecoderFactory when media3 supports it
                                @Suppress("DEPRECATION")
                                experimentalSetLegacyDecodingEnabled(true)
                            }.also { renderer ->
                                currentTextRenderer = renderer
                                currentSubtitleDecoder = decoder
                            }
                            currentTextRenderer
                        } else
                            it
                    }.toTypedArray()
                }
                .setTrackSelector(
                    trackSelector ?: getTrackSelector(
                        context,
                        maxVideoHeight
                    )
                )
                // Allows any seeking to be +- 0.3s to allow for faster seeking
                .setSeekParameters(SeekParameters(toleranceBeforeUs, toleranceAfterUs))
                .setLoadControl(
                    DefaultLoadControl.Builder()
                        .setTargetBufferBytes(
                            if (cacheSize <= 0) {
                                DefaultLoadControl.DEFAULT_TARGET_BUFFER_BYTES
                            } else {
                                if (cacheSize > Int.MAX_VALUE) Int.MAX_VALUE else cacheSize.toInt()
                            }
                        )
                        // Perf #5: smaller buffers for weak STBs
                        // (user-set videoBufferMs still wins).
                        // Audio compressor already defaults OFF
                        // (compressor_enabled_key default false),
                        // so no change needed there.
                        .setBackBuffer(
                            10000,
                            true
                        )
                        .setBufferDurationsMs(
                            15000,
                            if (videoBufferMs <= 0) {
                                30000
                            } else {
                                videoBufferMs.toInt()
                            },
                            DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
                            DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
                        ).build()
                )

        // Because "Java rules" the media3 team hates to do open classes so we have to copy paste the entire thing to add a custom extractor
        // This includes the updated MKV extractor that enabled seeking in formats where the seek information is at the back of the file
        val extractorFactor = UpdatedDefaultExtractorsFactory()
            .setFragmentedMp4ExtractorFlags(FragmentedMp4Extractor.FLAG_MERGE_FRAGMENTED_SIDX)

        // Create an online connection with cache for all online sources
        val dataSourceFactory = if (onlineSource == null) {
            null
        } else {
            // Audit-7 #27: synchronized build; a failed build
            // leaves the previous reference untouched.
            val cache = getCacheOrBuild(context, simpleCacheSize)

            val cacheFactory = CacheDataSource.Factory().apply {
                cache?.let { setCache(it) }
                setUpstreamDataSourceFactory(onlineSource)
            }
            cacheFactory
        }

        val defaultMediaSourceFactory = if (dataSourceFactory != null) {
            DefaultMediaSourceFactory(dataSourceFactory, extractorFactor)
        } else {
            DefaultMediaSourceFactory(context, extractorFactor)
        }

        // If there is only one item then treat it as normal, if multiple: concatenate the items.
        val videoMediaSource = if (mediaItemSlices.size == 1) {
            val item = mediaItemSlices.first()

            item.drm?.let { drm ->
                when (drm.uuid) {
                    CLEARKEY_DRM_UUID.toJavaUuid() -> {
                        // Use headers from DrmMetadata for media requests
                        val client = dataSourceFactory
                            ?: throw IllegalArgumentException("Must supply onlineSource")
                        // Audit-27: build via JSONObject — raw
                        // interpolation let a quote/backslash in
                        // provider-supplied kty/key/kid break or
                        // inject into the ClearKey JSON.
                        val clearKeyJson = JSONObject()
                            .put(
                                "keys",
                                JSONArray().put(
                                    JSONObject()
                                        .put("kty", drm.kty)
                                        .put("k", drm.key)
                                        .put("kid", drm.kid)
                                )
                            )
                            .put("type", "temporary")
                            .toString()
                        val drmCallback =
                            LocalMediaDrmCallback(clearKeyJson.toByteArray())
                        val manager = DefaultDrmSessionManager.Builder()
                            .setPlayClearSamplesWithoutKeys(true)
                            .setMultiSession(false)
                            .setKeyRequestParameters(drm.keyRequestParameters)
                            .setUuidAndExoMediaDrmProvider(
                                drm.uuid,
                                FrameworkMediaDrm.DEFAULT_PROVIDER
                            )
                            .build(drmCallback)
                        trackDrmSessionManager(manager)

                        DashMediaSource.Factory(client)
                            .setDrmSessionManagerProvider { manager }
                            .createMediaSource(item.mediaItem)
                    }

                    WIDEVINE_DRM_UUID.toJavaUuid(),
                    PLAYREADY_DRM_UUID.toJavaUuid() -> {
                        // Use headers from DrmMetadata for media requests
                        val client = dataSourceFactory
                            ?: throw IllegalArgumentException("Must supply onlineSource")
                        val drmCallback = HttpMediaDrmCallback(drm.licenseUrl, client)
                        val manager = DefaultDrmSessionManager.Builder()
                            .setPlayClearSamplesWithoutKeys(true)
                            .setMultiSession(true)
                            .setKeyRequestParameters(drm.keyRequestParameters)
                            .setUuidAndExoMediaDrmProvider(
                                drm.uuid,
                                FrameworkMediaDrm.DEFAULT_PROVIDER
                            )
                            .build(drmCallback)
                        trackDrmSessionManager(manager)

                        DashMediaSource.Factory(client)
                            .setDrmSessionManagerProvider { manager }
                            .createMediaSource(item.mediaItem)
                    }

                    else -> {
                        Log.e(
                            TAG,
                            "DRM Metadata class is not supported: ${drm::class.simpleName}"
                        )
                        null
                    }
                }
            } ?: run {
                defaultMediaSourceFactory.createMediaSource(item.mediaItem)
            }
        } else {
            try {
                val source = ConcatenatingMediaSource2.Builder()
                mediaItemSlices.forEach { item ->
                    source.add(
                        // The duration MUST be known for it to work properly, see https://github.com/google/ExoPlayer/issues/4727
                        ClippingMediaSource(
                            defaultMediaSourceFactory.createMediaSource(item.mediaItem),
                            item.durationUs
                        )
                    )
                }
                source.build()
            } catch (_: IllegalArgumentException) {
                @Suppress("DEPRECATION")
                val source =
                    ConcatenatingMediaSource() // FIXME figure out why ConcatenatingMediaSource2 seems to fail with Torrents only
                mediaItemSlices.forEach { item ->
                    source.addMediaSource(
                        // The duration MUST be known for it to work properly, see https://github.com/google/ExoPlayer/issues/4727
                        ClippingMediaSource(
                            defaultMediaSourceFactory.createMediaSource(item.mediaItem),
                            item.durationUs
                        )
                    )
                }
                source
            }
        }
        return exoPlayerBuilder.build().apply {
            setPlayWhenReady(playWhenReady)
            seekTo(currentWindow, playbackPosition)
            // Merge video, subtitles and external audio tracks
            val allSources = listOf(videoMediaSource) + subSources + audioSources
            setMediaSource(
                MergingMediaSource(*allSources.toTypedArray()),
                playbackPosition
            )
            setHandleAudioBecomingNoisy(true)
            setPlaybackSpeed(playBackSpeed)
            this.addAnalyticsListener(tracksAnalyticsListener)
        }
    }

    private fun loadExo(
        context: Context,
        mediaSlices: List<MediaItemSlice>,
        subSources: List<SingleSampleMediaSource>,
        audioSources: List<MediaSource> = emptyList(),
        onlineSource: HttpDataSource.Factory? = null,
    ) {
        Log.i(TAG, "loadExo")
        val settingsManager = PreferenceManager.getDefaultSharedPreferences(context)
        val maxVideoHeight = settingsManager.getInt(
            context.getString(if (context.isUsingMobileData()) R.string.quality_pref_mobile_data_key else R.string.quality_pref_key),
            Int.MAX_VALUE
        )
        val settings = AppSettings(context)

        try {
            hasUsedFirstRender = false

            val playWhenReady = if (settings.player.startPaused.get()) {
                false
            } else {
                isPlaying // this keep the current state of the player
            }

            // ye this has to be a val for whatever reason
            // this makes no sense
            exoPlayer = buildExoPlayer(
                context,
                mediaSlices,
                subSources,
                currentWindow,
                playbackPosition,
                playBackSpeed,
                cacheSize = cacheSize,
                videoBufferMs = videoBufferMs,
                playWhenReady = playWhenReady,
                subtitleOffset = currentSubtitleOffset,
                maxVideoHeight = maxVideoHeight,
                audioSources = audioSources,
                onlineSource = onlineSource,
            )

            event(PlayerAttachedEvent(exoPlayer))
            exoPlayer?.prepare()

            // For offline fragmented MP4s, FLAG_MERGE_FRAGMENTED_SIDX builds the SIDX seek map
            // incrementally as data is buffered. The initial seek resolves to the nearest merged
            // entry (~first fragment, 3 s). On STATE_READY, re-seek to the actual saved position.
            // This may only be reproducible on large and fairly long fragmented MP4 files with
            // multiple sidx boxes.
            //
            // Audit-7 #10: the old guard compared the saved
            // position against exoPlayer.duration right after
            // prepare(), when duration is still TIME_UNSET (a
            // huge negative) — so the listener was installed for
            // EVERY offline load and its READY seek stomped any
            // manual seek the user made while buffering. The
            // corrective seek now only fires when there is a
            // saved position at all, and never after the user
            // seeked somewhere else themselves.
            if (onlineSource == null && playbackPosition > 0L) {
                exoPlayer?.addListener(object : Player.Listener {
                    private var seekApplied = false
                    private var userSeeked = false

                    override fun onPositionDiscontinuity(
                        oldPosition: Player.PositionInfo,
                        newPosition: Player.PositionInfo,
                        reason: Int
                    ) {
                        if (reason == Player.DISCONTINUITY_REASON_SEEK &&
                            newPosition.positionMs != playbackPosition
                        ) {
                            userSeeked = true
                        }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (seekApplied || playbackState != Player.STATE_READY) return
                        seekApplied = true
                        exoPlayer?.removeListener(this)
                        if (!userSeeked) {
                            exoPlayer?.seekTo(currentWindow, playbackPosition)
                        }
                    }
                })
            }

            exoPlayer?.let { exo ->
                event(StatusEvent(CSPlayerLoading.IsBuffering, CSPlayerLoading.IsBuffering))
                isPlaying = exo.isPlaying
            }

            // we want to avoid an empty exoplayer from sending events
            // this is because we need PlayerAttachedEvent to be called to render the UI
            // but don't really want the rest like Player.STATE_ENDED calling next episode
            if (mediaSlices.isEmpty() && subSources.isEmpty()) {
                // Audit-7 #30: IsBuffering was already emitted
                // above, so returning silently left the UI on the
                // buffering spinner forever with no way out but
                // the back button. An empty source list IS an
                // error — surface it like one.
                event(
                    ErrorEvent(
                        IllegalStateException("No playable sources in the playlist")
                    )
                )
                return
            }

            LiveHelper.registerPlayer(exoPlayer)

            exoPlayer?.addListener(object : Player.Listener {
                override fun onTracksChanged(tracks: Tracks) {
                    safe {
                        val textTracks = tracks.groups.filter { it.type == TRACK_TYPE_TEXT }

                        playerSelectedSubtitleTracks =
                            textTracks.map { group ->
                                group.getFormats().mapNotNull { (format, index) ->
                                    // Audit-28 #3: group.isSelected is
                                    // true for the whole group, so
                                    // every subtitle in a multi-track
                                    // group looked selected. Ask per
                                    // track.
                                    (format.id?.stripTrackId()
                                        ?: return@mapNotNull null) to
                                        group.isTrackSelected(index)
                                }
                            }.flatten()

                        val exoPlayerReportedTracks =
                            tracks.groups.filter { it.type == TRACK_TYPE_TEXT }.getFormats()
                                .mapNotNull { (format, _) ->
                                    // Filter out non subs, already used subs and subs without languages
                                    // Audit-28 #4: external subs are
                                    // marked with language "_<name>"
                                    // (see getSubSources), but this
                                    // filtered "-" — so every external
                                    // subtitle was re-reported as an
                                    // embedded duplicate. Also skip
                                    // ids we already know as external.
                                    if (format.id == null ||
                                        format.language == null ||
                                        format.language?.startsWith("_") == true ||
                                        format.language?.startsWith("-") == true ||
                                        subtitleHelper.getAllSubtitles().any {
                                            it.origin != SubtitleOrigin.EMBEDDED_IN_VIDEO &&
                                                it.getId() == format.id?.stripTrackId()
                                        }
                                    ) return@mapNotNull null

                                    return@mapNotNull SubtitleData(
                                        // Nicer looking displayed names
                                        fromTagToLanguageName(format.language)
                                            ?: format.language!!,
                                        format.label ?: "",
                                        // See setPreferredTextLanguage
                                        format.id!!.stripTrackId(),
                                        SubtitleOrigin.EMBEDDED_IN_VIDEO,
                                        format.sampleMimeType ?: MimeTypes.APPLICATION_SUBRIP,
                                        emptyMap(),
                                        format.language,
                                    )
                                }

                        event(EmbeddedSubtitlesFetchedEvent(tracks = exoPlayerReportedTracks))
                        event(TracksChangedEvent())
                        event(SubtitlesUpdatedEvent())
                    }
                }

                // fixme: Use onPlaybackStateChanged(int) and onPlayWhenReadyChanged(boolean, int) instead.
                @Suppress("OVERRIDE_DEPRECATION")
                override fun onPlayerStateChanged(playWhenReady: Boolean, playbackState: Int) {
                    exoPlayer?.let { exo ->
                        event(
                            StatusEvent(
                                wasPlaying = if (isPlaying) CSPlayerLoading.IsPlaying else CSPlayerLoading.IsPaused,
                                isPlaying =
                                    when (playbackState) {
                                        Player.STATE_ENDED -> CSPlayerLoading.IsEnded
                                        Player.STATE_BUFFERING -> CSPlayerLoading.IsBuffering
                                        else -> if (exo.isPlaying) CSPlayerLoading.IsPlaying else CSPlayerLoading.IsPaused
                                    }
                            )
                        )
                        isPlaying = exo.isPlaying
                    }

                    when (playbackState) {
                        Player.STATE_READY -> {
                            onRenderFirst()
                        }

                        else -> {}
                    }


                    if (playWhenReady) {
                        when (playbackState) {
                            Player.STATE_READY -> {

                            }

                            Player.STATE_ENDED -> {
                                event(VideoEndedEvent())
                            }

                            Player.STATE_BUFFERING -> {
                                updatedTime(source = PlayerEventSource.Player)
                            }

                            Player.STATE_IDLE -> {

                            }

                            else -> Unit
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    // If the Network fails then ignore the exception if the duration is set.
                    // This is to switch mirrors automatically if the stream has not been fetched, but
                    // allow playing the buffer without internet as then the duration is fetched.
                    when {
                        error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                                && exoPlayer?.duration != TIME_UNSET -> {
                            // Audit-4 #14: bounded by the auto-retry
                            // budget; past it the error surfaces.
                            if (consumeAutoRetry()) {
                                exoPlayer?.prepare()
                            } else {
                                event(ErrorEvent(error))
                            }
                        }

                        error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> {
                            // Re-initialize player at the current live window default position.
                            if (consumeAutoRetry()) {
                                exoPlayer?.seekToDefaultPosition()
                                exoPlayer?.prepare()
                            } else {
                                event(ErrorEvent(error))
                            }
                        }

                        // PlaylistStuckException usually happens when the player position is ahead of the live window.
                        // Seek to the default location in that case
                        error.cause is HlsPlaylistTracker.PlaylistStuckException -> {
                            // Audit-4 #14: same auto-retry budget as
                            // the other prepare() branches.
                            if (consumeAutoRetry()) {
                                val position =
                                    exoPlayer?.currentPosition ?: exoPlayer?.duration ?: 0

                                // Seek to live head
                                val aheadOfLive =
                                    LiveHelper.getLiveManager(exoPlayer)
                                        ?.getTimeAheadOfLive(position)
                                        ?: 0

                                if (aheadOfLive > 100) {
                                    exoPlayer?.seekTo(position - aheadOfLive)
                                } else {
                                    exoPlayer?.seekToDefaultPosition()
                                }
                                exoPlayer?.prepare()
                            } else {
                                event(ErrorEvent(error))
                            }
                        }


                        else -> {
                            event(ErrorEvent(error))
                        }
                    }

                    super.onPlayerError(error)
                }

                //override fun onCues(cues: MutableList<Cue>) {
                //    super.onCues(cues.map { cue -> cue.buildUpon().setText("Hello world").setSize(Cue.DIMEN_UNSET).build() })
                //}

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    super.onIsPlayingChanged(isPlaying)
                    if (isPlaying) {
                        event(RequestAudioFocusEvent())
                        onRenderFirst()
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    super.onPlaybackStateChanged(playbackState)
                    when (playbackState) {
                        Player.STATE_READY -> {

                        }

                        Player.STATE_ENDED -> {
                            // Audit-16 #1: no autoplay advance
                            // here — onPlayerStateChanged emits
                            // VideoEndedEvent for this same
                            // transition and PlayerView's handler
                            // performs the (single) advance.
                            // Advancing in both listeners skipped
                            // an episode on every video end.
                        }

                        Player.STATE_BUFFERING -> {
                            updatedTime(source = PlayerEventSource.Player)
                        }

                        Player.STATE_IDLE -> {
                            // IDLE
                        }

                        else -> Unit
                    }
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    super.onVideoSizeChanged(videoSize)
                    event(ResizedEvent(height = videoSize.height, width = videoSize.width))
                }

                override fun onRenderedFirstFrame() {
                    super.onRenderedFirstFrame()
                    onRenderFirst()
                    updatedTime(source = PlayerEventSource.Player)
                }
            }.also { playerListener = it })
        } catch (t: Throwable) {
            Log.e(TAG, "loadExo error", t)
            event(ErrorEvent(t))
        }
    }

    private var lastTimeStamps: List<VideoSkipStamp> = emptyList()

    // Audit-7 #28: handles of the scheduled timestamp messages.
    // They were created with setDeleteAfterDelivery(false) and
    // the handles thrown away, so every addTimeStamps() call
    // stacked another permanent set of messages on the player —
    // old episodes' stamps kept firing updatedTime() forever.
    // Audit-16 #13: listening-percentage messages, tracked
    // like the timestamp messages below — they used to be
    // sent with the handle discarded, living for the whole
    // player lifetime and re-firing on every seek pass.
    private val listeningPercentageMessages =
        mutableListOf<androidx.media3.exoplayer.PlayerMessage>()
    private val timestampMessages =
        mutableListOf<androidx.media3.exoplayer.PlayerMessage>()

    // Audit-17 #3: the two lists are cancelled separately
    // — Audit-16 #13 merged them into this one function,
    // so every addTimeStamps() (fired when SkipAPI stamps
    // arrive, typically after the first frame) also killed
    // the listening-percentage messages for the episode.
    // addTimeStamps cancels only its own list; the release
    // path cancels both (see releasePlayer).
    private fun cancelListeningPercentageMessages() {
        synchronized(listeningPercentageMessages) {
            listeningPercentageMessages.forEach { it.cancel() }
            listeningPercentageMessages.clear()
        }
    }

    private fun cancelTimestampMessages() {
        synchronized(timestampMessages) {
            timestampMessages.forEach { it.cancel() }
            timestampMessages.clear()
        }
    }

    // Audit-18 #2: the stamp PlayerMessages are bound to
    // the ExoPlayer instance that existed when they were
    // added, and releasePlayer() (run by every loadPlayer)
    // destroys them with it. Nothing re-installed them for
    // a same-episode reload (mirror change, manual subtitle
    // pick), so the skip button died until the episode
    // changed. Re-apply the stored stamps to the new player.
    private fun reapplyTimeStampsIfSameEpisode(sameEpisode: Boolean) {
        if (sameEpisode && lastTimeStamps.isNotEmpty()) {
            addTimeStamps(lastTimeStamps)
        }
    }

    override fun addTimeStamps(timeStamps: List<VideoSkipStamp>) {
        lastTimeStamps = timeStamps
        cancelTimestampMessages()
        timeStamps.forEach { timestamp ->
            exoPlayer?.createMessage { _, _ ->
                updatedTime(source = PlayerEventSource.Player)
                //if (payload is EpisodeSkip.SkipStamp) // this should always be true
                //    onTimestampInvoked?.invoke(payload)
            }
                ?.setLooper(Looper.getMainLooper())
                ?.setPosition(timestamp.timestamp.startMs)
                //?.setPayload(timestamp)
                ?.setDeleteAfterDelivery(false)
                ?.send()
                ?.let { message ->
                    synchronized(timestampMessages) {
                        timestampMessages.add(message)
                    }
                }
        }
        updatedTime(source = PlayerEventSource.Player)
    }

    fun onRenderFirst() {
        if (hasUsedFirstRender) { // this insures that we only call this once per player load
            return
        }
        Log.i(TAG, "Rendered first frame")
        hasUsedFirstRender = true

        setPreferredSubtitles(currentSubtitles)
        val format = exoPlayer?.videoFormat
        val width = format?.width
        val height = format?.height
        if (height != null && width != null) {
            event(ResizedEvent(width = width, height = height))
            updatedTime()
            exoPlayer?.apply {
                requestedListeningPercentages?.forEach { percentage ->
                    createMessage { _, _ ->
                        updatedTime()
                    }
                        .setLooper(Looper.getMainLooper())
                        .setPosition(contentDuration * percentage / 100)
                        //   .setPayload(customPayloadData)
                        .setDeleteAfterDelivery(false)
                        .send()
                        ?.let { message ->
                            synchronized(listeningPercentageMessages) {
                                listeningPercentageMessages.add(message)
                            }
                        }
                }
            }
        }
    }

    private fun loadOfflinePlayer(context: Context, data: ExtractorUri) {
        Log.i(TAG, "loadOfflinePlayer")
        try {
            currentDownloadedFile = data

            val mediaItem = getMediaItem(MimeTypes.VIDEO_MP4, data.uri)
            val offlineSourceFactory = context.createOfflineSource()

            val (subSources, activeSubtitles) = getSubSources(
                offlineSourceFactory = offlineSourceFactory,
                subHelper = subtitleHelper,
                interceptor = null,
            )

            subtitleHelper.setActiveSubtitles(activeSubtitles.toSet())
            loadExo(context, listOf(MediaItemSlice(mediaItem, Long.MIN_VALUE)), subSources)
        } catch (t: Throwable) {
            Log.e(TAG, "loadOfflinePlayer error", t)
            event(ErrorEvent(t))
        }
    }

    // Audit-27: the video interceptor may inject auth
    // headers; only apply it to subtitle/audio tracks served
    // from the same host as the video, never leak it to
    // third-party subtitle/audio hosts.
    private fun scopedInterceptor(
        interceptor: Interceptor?,
        originHost: String?,
        trackUrl: String,
    ): Interceptor? {
        if (interceptor == null || originHost == null) return null
        val host = try {
            Uri.parse(trackUrl).host
        } catch (_: Exception) {
            null
        }
        return if (host != null && host.equals(originHost, ignoreCase = true)) {
            interceptor
        } else {
            null
        }
    }

    private fun getSubSources(
        offlineSourceFactory: DataSource.Factory?,
        subHelper: PlayerSubtitleHelper,
        interceptor: Interceptor?,
        originHost: String? = null,
        originPublic: Boolean = false,
    ): Pair<List<SingleSampleMediaSource>, List<SubtitleData>> {
        val activeSubtitles = ArrayList<SubtitleData>()
        val subSources = subHelper.getAllSubtitles().mapNotNull { sub ->
            val subConfig = MediaItem.SubtitleConfiguration.Builder(sub.getFixedUrl().toUri())
                .setMimeType(sub.mimeType)
                .setLanguage("_${sub.name}")
                .setId(sub.getId())
                .setSelectionFlags(0)
                .build()
            when (sub.origin) {
                // Audit-23 #21: embedded tracks already live in
                // the video source and are selected by track id.
                // Building a SingleSampleMediaSource for them
                // used the backend track id ("1", "eng") as a
                // file URI — the merging source then errored on
                // reload/mirror switch and could cascade through
                // every mirror of a healthy video.
                SubtitleOrigin.EMBEDDED_IN_VIDEO -> {
                    activeSubtitles.add(sub)
                    null
                }

                SubtitleOrigin.DOWNLOADED_FILE -> {
                    if (offlineSourceFactory != null) {
                        activeSubtitles.add(sub)
                        SingleSampleMediaSource.Factory(offlineSourceFactory)
                            .createMediaSource(subConfig, TIME_UNSET)
                    } else {
                        null
                    }
                }

                SubtitleOrigin.URL -> {
                    val dataSourceFactory = createOnlineSource(
                        sub.headers,
                        scopedInterceptor(interceptor, originHost, sub.getFixedUrl()),
                        originPublic,
                    )
                    activeSubtitles.add(sub)
                    SingleSampleMediaSource.Factory(dataSourceFactory)
                        .createMediaSource(subConfig, TIME_UNSET)
                }
            }
        }
        return Pair(subSources, activeSubtitles)
    }

    /**
     * Creates audio media sources from ExtractorLink's audioTracks
     * @param audioTracks List of audio tracks from ExtractorLink
     * @return List of MediaSource for audio tracks
     */
    private fun getAudioSources(
        audioTracks: List<AudioFile>,
        interceptor: Interceptor?,
        originHost: String? = null,
        originPublic: Boolean = false,
    ): List<MediaSource> {
        return audioTracks.mapNotNull { audio ->
            try {
                val mediaItem = getMediaItem(MimeTypes.AUDIO_UNKNOWN, audio.url)
                val dataSourceFactory = createOnlineSource(
                    audio.headers,
                    scopedInterceptor(interceptor, originHost, audio.url),
                    originPublic,
                )
                DefaultMediaSourceFactory(dataSourceFactory).createMediaSource(mediaItem)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create audio source: ${e.message}")
                null
            }
        }
    }

    override fun isActive(): Boolean {
        return exoPlayer != null
    }

    @SuppressLint("UnsafeOptInUsageError")
    @OptIn(InternalAPI::class)
    @MainThread
    // Audit-14 #64: the retry parameter was never read by
    // the body and never passed by either caller — removed.
    private fun loadOnlinePlayer(context: Context, link: ExtractorLink) {
        Log.i(TAG, "loadOnlinePlayer ${link.name} (${link.type})")
        try {
            val mime = when (link.type) {
                ExtractorLinkType.M3U8 -> MimeTypes.APPLICATION_M3U8
                ExtractorLinkType.DASH -> MimeTypes.APPLICATION_MPD
                ExtractorLinkType.VIDEO -> MimeTypes.VIDEO_MP4
                ExtractorLinkType.TORRENT, ExtractorLinkType.MAGNET -> {
                    // Fork change: the torrent engine (torrentserver lib +
                    // Torrent.kt) was removed on 2026-11-20 (owner slimming
                    // pick 2), so torrent and magnet links end here with a
                    // clear error instead of starting a torrent server.
                    val errorMessage = context.getString(R.string.torrent_not_supported)
                    event(ErrorEvent(ErrorLoadingException(errorMessage)))
                    return
                }
            }

            currentLink = link

            // Audit-28 #2: a DRM license URL is POSTed to
            // by HttpMediaDrmCallback; from a public link
            // it must not point into the LAN. The guarded
            // data source below is the backstop, this
            // fails the load with a clear error instead
            // of a mid-playback DRM failure.
            val originPublic = linkOriginIsPublic(link)
            // Audit-28 (Rendah): cap DRM signature/metadata
            // fields — kid/key/kty are short base64url
            // values and a license URL is a URL; megabyte
            // fields only bloat the ClearKey JSON / license
            // request built from them.
            if (link is DrmExtractorLink &&
                ((link.kid?.length ?: 0) > 4096 ||
                    (link.key?.length ?: 0) > 4096 ||
                    (link.kty?.length ?: 0) > 256 ||
                    (link.licenseUrl?.length ?: 0) > 16_384)
            ) {
                event(
                    ErrorEvent(
                        ErrorLoadingException(
                            "DRM metadata fields too large"
                        )
                    )
                )
                return
            }
            if (link is DrmExtractorLink && originPublic &&
                !link.licenseUrl.isNullOrBlank() &&
                !isPublicHttpUrlInternal(link.licenseUrl)
            ) {
                event(
                    ErrorEvent(
                        ErrorLoadingException(
                            "DRM license URL leaves the public internet"
                        )
                    )
                )
                return
            }


            val mediaItems = when (link) {
                is ExtractorLinkPlayList -> link.playlist.map {
                    MediaItemSlice(getMediaItem(mime, it.url), it.durationUs)
                }

                is DrmExtractorLink -> {
                    listOf(
                        // Single sliced list with unset length
                        MediaItemSlice(
                            getMediaItem(mime, link.url), Long.MIN_VALUE,
                            drm = DrmMetadata(
                                kid = link.kid,
                                key = link.key,
                                uuid = link.uuid.toJavaUuid(),
                                kty = link.kty,
                                licenseUrl = link.licenseUrl,
                                keyRequestParameters = link.keyRequestParameters,
                            )
                        )
                    )
                }

                else -> listOf(
                    // Single sliced list with unset length
                    MediaItemSlice(getMediaItem(mime, link.url), Long.MIN_VALUE)
                )
            }

            // For DASH or HLS single streams (non-playlist), prefer the player's default
            // live position instead of starting at 0. Use TIME_UNSET to let ExoPlayer pick
            // the live/default position when no explicit start position was provided.
            if (playbackPosition == 0L && (link.type == ExtractorLinkType.M3U8 || link.type == ExtractorLinkType.DASH)) {
                playbackPosition = TIME_UNSET
            }

            val provider = getApiFromNameNull(link.source)
            val interceptor: Interceptor? = provider?.getVideoInterceptor(link)

            val onlineSourceFactory =
                createVideoSource(
                    link = link,
                    // Audit-28 #2: no Cronet engine needed
                    // for a public link (see createVideoSource).
                    engine = if (originPublic) null else
                        tryCreateEngine(context, simpleCacheSize),
                    interceptor = interceptor
                )

            val offlineSourceFactory = context.createOfflineSource()

            val originHost = try {
                Uri.parse(link.url).host
            } catch (_: Exception) {
                null
            }
            val (subSources, activeSubtitles) = getSubSources(
                offlineSourceFactory = offlineSourceFactory,
                subHelper = subtitleHelper,
                interceptor = interceptor,
                originHost = originHost,
                originPublic = originPublic,
            )

            // Create audio sources from ExtractorLink's audioTracks
            val audioSources = getAudioSources(
                audioTracks = link.audioTracks,
                interceptor = interceptor,
                originHost = originHost,
                originPublic = originPublic,
            )

            subtitleHelper.setActiveSubtitles(activeSubtitles.toSet())

            loadExo(
                context = context,
                mediaSlices = mediaItems,
                subSources = subSources,
                audioSources = audioSources,
                onlineSource = onlineSourceFactory
            )
        } catch (t: Throwable) {
            Log.e(TAG, "loadOnlinePlayer error", t)
            event(ErrorEvent(t))
        }
    }

    override fun reloadPlayer(context: Context) {
        Log.i(TAG, "reloadPlayer")

        releasePlayer(false)
        currentLink?.let {
            loadOnlinePlayer(context, it)
            // Audit-19 #1: reloadPlayer bypasses loadPlayer,
            // so the Audit-18 #2 stamp re-apply never fired
            // here — and this is the path manual subtitle
            // selection takes. A reload is always the same
            // episode.
            reapplyTimeStampsIfSameEpisode(true)
        } ?: currentDownloadedFile?.let {
            loadOfflinePlayer(context, it)
            reapplyTimeStampsIfSameEpisode(true)
        }
    }

    private val tracksAnalyticsListener = object : AnalyticsListener {

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?
        ) {
            event(TracksChangedEvent())
        }

        override fun onAudioInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?
        ) {
            event(TracksChangedEvent())
        }

        override fun onVideoDisabled(
            eventTime: AnalyticsListener.EventTime,
            decoderCounters: DecoderCounters
        ) {
            event(TracksChangedEvent())
        }

        override fun onAudioDisabled(
            eventTime: AnalyticsListener.EventTime,
            decoderCounters: DecoderCounters
        ) {
            event(TracksChangedEvent())
        }
    }

}
