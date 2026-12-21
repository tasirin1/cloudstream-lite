package com.lagradost.cloudstream3.ui.player

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import kotlin.math.abs

/**
 * Slim #23: link ordering is quality-only. The source-priority
 * profiles are gone; this keeps the exact default-profile values
 * (quality defaultPriority + the old default source priority of 1),
 * so playback/download mirror order is unchanged for anyone who
 * never customised a profile.
 */
internal fun getLinkPriority(linkData: ExtractorLink?): Int {
    val target = linkData?.quality ?: return Qualities.Unknown.defaultPriority + 1
    return Qualities.entries.minBy { abs(it.value - target) }.defaultPriority + 1
}
