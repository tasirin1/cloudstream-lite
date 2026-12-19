package com.mihon.presentation.settings

import com.mihon.presentation.settings.widget.ColorPreferenceWidget
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import com.mihon.material.BaseSliderItem
import com.mihon.presentation.settings.widget.EditTextPreferenceWidget
import com.mihon.presentation.settings.widget.InfoWidget
import com.mihon.presentation.settings.widget.ListPreferenceWidget
import com.mihon.presentation.settings.widget.MultiSelectListPreferenceWidget
import com.mihon.presentation.settings.widget.PrefsHorizontalPadding
import com.mihon.presentation.settings.widget.PrefsVerticalPadding
import com.mihon.presentation.settings.widget.SwitchPreferenceWidget
import com.mihon.presentation.settings.widget.TextPreferenceWidget
import com.mihon.presentation.settings.widget.TitleFontSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

val LocalPreferenceHighlighted = compositionLocalOf(structuralEqualityPolicy()) { false }
val LocalPreferenceMinHeight = compositionLocalOf(structuralEqualityPolicy()) { 56.dp }

@Composable
fun StatusWrapper(
    item: Preference.PreferenceItem<*, *>,
    highlightKey: String?,
    content: @Composable () -> Unit,
) {
    val enabled = item.enabled
    val highlighted = item.title == highlightKey
    AnimatedVisibility(
        visible = enabled,
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut(),
        content = {
            CompositionLocalProvider(
                LocalPreferenceHighlighted provides highlighted,
                content = content,
            )
        },
    )
}

@Composable
internal fun PreferenceItem(
    item: Preference.PreferenceItem<*, *>,
    highlightKey: String?,
) {
    val scope = rememberCoroutineScope()
    // Audit-23 #42: every change launched its own coroutine
    // and preference.set() ran after the suspend
    // onValueChanged finished, so rapid toggles/slider steps
    // could complete out of order and an older value
    // overwrote the newer one; an exception in onValueChanged
    // crashed. Changes for one item are now serialized in
    // submission order and failures are contained.
    // Audit-24 #31: item instances are rebuilt on every
    // recomposition, so remember(item) minted a fresh mutex
    // each time and serialization never actually happened.
    val changeMutex = remember(item.title) { Mutex() }
    fun launchChange(block: suspend () -> Unit) {
        // Audit-23 #59: this called launchChange itself
        // (infinite recursion on first toggle) — the batch
        // replace that introduced the helper also rewrote
        // its own scope.launch.
        scope.launch {
            changeMutex.withLock {
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // contained: a failing preference handler
                    // must not crash the settings screen
                }
            }
        }
    }
    StatusWrapper(
        item = item,
        highlightKey = highlightKey,
    ) {
        when (item) {
            is Preference.PreferenceItem.SwitchPreference -> {
                val value by item.preference.collectAsState()
                SwitchPreferenceWidget(
                    title = item.title,
                    subtitle = item.subtitle,
                    icon = item.icon,
                    checked = value,
                    onCheckedChanged = { newValue ->
                        launchChange {
                            if (item.onValueChanged(newValue)) {
                                item.preference.set(newValue)
                            }
                        }
                    },
                )
            }

            is Preference.PreferenceItem.ColorPreference -> {
                val color = item.preference.collectAsState()
                val derivedColor = Color(color.value)
                ColorPreferenceWidget(
                    title = item.title,
                    subtitle = item.subtitle,
                    icon = item.icon,
                    color = derivedColor,
                    onValueChange = { newValue ->
                        launchChange {
                            if(item.onValueChanged(newValue.toArgb())) {
                                item.preference.set(newValue.toArgb())
                            }
                        }
                    },
                )
            }

            is Preference.PreferenceItem.ListPreference<*> -> {
                val value by item.preference.collectAsState()
                ListPreferenceWidget(
                    value = value,
                    title = item.title,
                    subtitle = item.internalSubtitleProvider(value, item.entries),
                    icon = item.icon,
                    entries = item.entries,
                    iconProvider = item::InternalIconProvider,
                    onValueChange = { newValue ->
                        launchChange {
                            if (item.internalOnValueChanged(newValue)) {
                                item.internalSet(newValue)
                            }
                        }
                    },
                )
            }

            is Preference.PreferenceItem.MultiSelectListPreference<*> -> {
                val values by item.preference.collectAsState()
                MultiSelectListPreferenceWidget(
                    values = values,
                    title = item.title,
                    subtitle = item.internalSubtitleProvider(values, item.entries),
                    icon = item.icon,
                    entries = item.entries,
                    onValuesChange = { newValues ->
                        launchChange {
                            if (item.internalOnValueChanged(newValues)) {
                                item.internalSet(newValues)
                            }
                        }
                    },
                )
            }

            is Preference.PreferenceItem.TextPreference -> {
                TextPreferenceWidget(
                    title = item.title,
                    subtitle = item.subtitle,
                    icon = item.icon,
                    widget = item.widget,
                    onPreferenceClick = item.onClick,
                )
            }

            is Preference.PreferenceItem.EditTextPreference -> {
                val values by item.preference.collectAsState()
                EditTextPreferenceWidget(
                    title = item.title,
                    subtitle = item.subtitle,
                    icon = item.icon,
                    value = values,
                    onConfirm = {
                        changeMutex.withLock {
                            try {
                                val accepted = item.onValueChanged(it)
                                if (accepted) item.preference.set(it)
                                accepted
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                false
                            }
                        }
                    },
                )
            }
            is Preference.PreferenceItem.InfoPreference -> {
                InfoWidget(text = item.title)
            }

            is Preference.PreferenceItem.CustomPreference -> {
                item.content()
            }

            is Preference.PreferenceItem.SliderPreference -> {
                val state by item.preference.collectAsState()
                BaseSliderItem(
                    value = state,
                    valueRange = item.valueRange,
                    steps = item.steps,
                    title = item.title,
                    subtitle = item.subtitle,
                    valueString = item.valueString.takeUnless { it.isNullOrEmpty() }
                        ?: state.toString(),
                    onChange = { newValue ->
                        launchChange {
                            if(item.onValueChanged(newValue)) {
                                item.preference.set(newValue)
                            }
                        }
                    },
                    titleStyle = MaterialTheme.typography.titleLarge.copy(fontSize = TitleFontSize),
                    modifier = Modifier.padding(
                        horizontal = PrefsHorizontalPadding,
                        vertical = PrefsVerticalPadding,
                    ),
                    icon = item.icon
                )
            }
        }
    }
}
