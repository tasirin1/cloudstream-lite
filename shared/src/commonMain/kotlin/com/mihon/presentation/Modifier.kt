package com.mihon.presentation

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import com.mihon.material.SECONDARY_ALPHA


fun Modifier.secondaryItemAlpha(): Modifier = this.alpha(SECONDARY_ALPHA)
