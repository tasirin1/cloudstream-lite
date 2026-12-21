package com.lagradost.cloudstream4.theme

import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import com.lagradost.cloudstream4.R

// The only ProductSans copy: shared/src/androidMain/res/font. Merged into
// the APK once, it also backs the app @font/google_sans XML family.
// Slim #3: only the four variants anything requests (400 regular/italic
// body + subtitle italic, 500 medium Material typography, 700 bold
// textStyle); thin/light/black and the other italics were never
// selected, and SemiBold/bold-italic resolve to the nearest of these.
internal actual fun googleSansFontFamily(): FontFamily = FontFamily(
    Font(R.font.productsans_regular, weight = FontWeight.W400, style = FontStyle.Normal),
    Font(R.font.productsans_italic, weight = FontWeight.W400, style = FontStyle.Italic),
    Font(R.font.productsans_medium, weight = FontWeight.W500, style = FontStyle.Normal),
    Font(R.font.productsans_bold, weight = FontWeight.W700, style = FontStyle.Normal),
)
