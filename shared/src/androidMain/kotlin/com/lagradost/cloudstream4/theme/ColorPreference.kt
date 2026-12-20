package com.lagradost.cloudstream4.theme

/** TODO: This should be replaced with a better system */

// Audit-25 #8: the theme picker was removed; ignore legacy
// stored values (e.g. restored from an old backup) so Compose
// and legacy views agree on the default theme. This also fixes
// "Blue", which Compose applied but the legacy overlay never
// had, leaving the two halves different colours.
fun perfToMode(perf: String?) = CloudStreamThemeMode.AmoledLight

fun perfToColor(perf: String?) = CloudStreamPrimaryColor.NORMAL
