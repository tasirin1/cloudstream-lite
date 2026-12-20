package com.lagradost.cloudstream4.theme

import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import com.lagradost.cloudstream4.R

// The only ProductSans copy: shared/src/androidMain/res/font. Merged into
// the APK once, it also backs the app @font/google_sans XML family.
internal actual fun googleSansFontFamily(): FontFamily = FontFamily(
    Font(R.font.productsans_thin, weight = FontWeight.W100, style = FontStyle.Normal),
    Font(R.font.productsans_thinitalic, weight = FontWeight.W100, style = FontStyle.Italic),
    Font(R.font.productsans_light, weight = FontWeight.W300, style = FontStyle.Normal),
    Font(R.font.productsans_lightitalic, weight = FontWeight.W300, style = FontStyle.Italic),
    Font(R.font.productsans_regular, weight = FontWeight.W400, style = FontStyle.Normal),
    Font(R.font.productsans_italic, weight = FontWeight.W400, style = FontStyle.Italic),
    Font(R.font.productsans_medium, weight = FontWeight.W500, style = FontStyle.Normal),
    Font(R.font.productsans_mediumitalic, weight = FontWeight.W500, style = FontStyle.Italic),
    Font(R.font.productsans_bold, weight = FontWeight.W700, style = FontStyle.Normal),
    Font(R.font.productsans_bolditalic, weight = FontWeight.W700, style = FontStyle.Italic),
    Font(R.font.productsans_black, weight = FontWeight.W900, style = FontStyle.Normal),
    Font(R.font.productsans_blackitalic, weight = FontWeight.W900, style = FontStyle.Italic),
)
