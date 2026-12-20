package com.lagradost.cloudstream4.theme

import androidx.compose.ui.text.font.FontFamily

// ProductSans now lives only in shared androidMain res/font (single APK
// copy). No JVM app ships from this repo, so JVM falls back to the
// default family instead of embedding a second copy of the fonts.
internal actual fun googleSansFontFamily(): FontFamily = FontFamily.Default
