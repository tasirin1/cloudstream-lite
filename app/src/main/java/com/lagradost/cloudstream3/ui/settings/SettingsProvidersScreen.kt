package com.lagradost.cloudstream3.ui.settings

import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType

/** Dead2 #2: the providers settings screen was merged into
 * other places; only this label helper is still used. */
object SettingsProvidersScreen {
    fun TvType.toStringRes() = when (this) {
        TvType.TvSeries -> R.string.tv_series_singular
        TvType.Anime -> R.string.anime_singular
        TvType.OVA -> R.string.ova_singular
        TvType.AnimeMovie -> R.string.movies_singular
        TvType.Cartoon -> R.string.cartoons_singular
        TvType.Documentary -> R.string.documentaries_singular
        TvType.Movie -> R.string.movies_singular
        TvType.Torrent -> R.string.torrent_singular
        TvType.AsianDrama -> R.string.asian_drama_singular
        TvType.Live -> R.string.live_singular
        TvType.Others -> R.string.other_singular
        TvType.NSFW -> R.string.nsfw_singular
        TvType.Music -> R.string.music_singular
        TvType.AudioBook -> R.string.audio_book_singular
        TvType.CustomMedia -> R.string.custom_media_singular
        TvType.Audio -> R.string.audio_singular
        TvType.Podcast -> R.string.podcast_singular
        TvType.Video -> R.string.video_singular
    }
}
