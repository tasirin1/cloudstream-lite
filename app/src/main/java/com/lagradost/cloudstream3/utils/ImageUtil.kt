package com.lagradost.cloudstream3.utils

import android.content.Context
import android.graphics.Bitmap
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import coil3.Image
import coil3.asImage

/// Type safe any image, because THIS IS NOT PYTHON
sealed class UiImage {
    data class Image(
        val url: String,
        val headers: Map<String, String>? = null
    ) : UiImage()

    data class Drawable(@DrawableRes val resId: Int) : UiImage()
    data class Bitmap(val bitmap: android.graphics.Bitmap) : UiImage()
}

fun getImageFromDrawable(context: Context, drawableRes: Int): Image? {
    return ContextCompat.getDrawable(context, drawableRes)?.asImage()
}

