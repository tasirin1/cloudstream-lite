package com.lagradost.cloudstream3.ui.player

import android.content.Context
import android.os.Looper
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer

/**
 * The lite-only build does not ship nextlib/FFmpeg at all (this used
 * to be the lite flavor's replacement for the nextlib-based factory):
 * software decoding stays off (the TV default upstream as well) and
 * playback uses the platform hardware decoders via
 * [DefaultRenderersFactory]. Only the FFmpeg extension renderers are
 * absent, so the software decoding setting simply has no extra
 * effect.
 */
@UnstableApi
class FixedNextRenderersFactory(
    context: Context,
) : DefaultRenderersFactory(context) {

    override fun buildTextRenderers(
        context: Context,
        output: TextOutput,
        outputLooper: Looper,
        extensionRendererMode: Int,
        out: ArrayList<Renderer>
    ) {
        out.add(TextRenderer(output, outputLooper))
    }

}

@UnstableApi
open class FixedNextRenderersFactoryWithoutVideo(
    context: Context,
) : DefaultRenderersFactory(context) {

    override fun buildTextRenderers(
        context: Context,
        output: TextOutput,
        outputLooper: Looper,
        extensionRendererMode: Int,
        out: ArrayList<Renderer>
    ) {
        out.add(TextRenderer(output, outputLooper))
    }


    companion object {
        const val TAG = "NextRenderersFactory"
    }
}
