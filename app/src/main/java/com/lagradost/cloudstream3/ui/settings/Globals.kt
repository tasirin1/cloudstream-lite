package com.lagradost.cloudstream3.ui.settings

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.navigation.NavOptions
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream4.compose.DeviceLayout.Companion.isAutoTv

object Globals {

    const val PHONE: Int = 0b00001
    const val TV: Int = 0b00010
    const val EMULATOR: Int = 0b00100
    private const val INVALID = -1
    private var layoutId = INVALID

    private fun Context.getLayoutInt(): Int {
        val settingsManager = PreferenceManager.getDefaultSharedPreferences(this)
        return settingsManager.getInt(this.getString(R.string.app_layout_key), -1)
    }

    fun Context.updateTv() {
        layoutId = when (getLayoutInt()) {
            -1 -> if (isAutoTv(this)) TV else PHONE
            0 -> PHONE
            1 -> TV
            2 -> EMULATOR
            else -> PHONE
        }
    }

    /** Returns true if the current orientation is landscape. */
    fun isLandscape(): Boolean =
        isLayout(TV or EMULATOR) ||
                Resources.getSystem().configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    /** Returns true if the layout is any of the flags,
     * so isLayout(TV or EMULATOR) is a valid statement for checking if the layout is in the emulator
     * or tv. Auto will become the "TV" or the "PHONE" layout.
     *
     * Valid flags are: PHONE, TV, EMULATOR
     * */
    fun isLayout(flags: Int): Boolean {
        return (layoutId and flags) != 0
    }

    /**
     * Perf2 #2: UI animations/transitions are disabled on the TV
     * layout (weak STBs pay full-screen frames for poster
     * crossfades, nav scale/fade, RecyclerView item animations
     * and Compose focus animations). Phone/emulator
     * layouts keep the exact previous behaviour. Before
     * [updateTv] has run the layout is unknown, so animations
     * stay enabled (previous behaviour) in that case.
     */
    fun animationsEnabled(): Boolean = layoutId == INVALID || !isLayout(TV)

    /**
     * Slim #11: explicit no-animation options for TV, or
     * null when animations are enabled (the nav graph's
     * own action animations then apply, as before).
     *
     * Perf2 #2 only gated the tab bar; every action in
     * mobile_navigation.xml carries enter/exit scale+fade
     * animations, so result/player/settings/setup
     * navigation still animated full-screen on TV/STB.
     * Passing explicit options overrides the action's
     * options entirely — safe here because graph actions
     * carry animations only (no popUpTo/launchSingleTop).
     * Pop animations are zeroed too, so Back does not
     * animate either. Every navigate() call site must
     * pass this (or its own options) — see UIHelper.
     */
    fun noAnimNavOptions(): NavOptions? =
        if (animationsEnabled()) {
            null
        } else {
            NavOptions.Builder()
                .setEnterAnim(0)
                .setExitAnim(0)
                .setPopEnterAnim(0)
                .setPopExitAnim(0)
                .build()
        }
}
