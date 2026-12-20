package com.mihon.presentation.settings

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.generated.resources.Res
import com.lagradost.cloudstream4.generated.resources.no_results_found
import com.mihon.presentation.secondaryItemAlpha
import com.mihon.presentation.settings.widget.TextPreferenceWidget
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import org.jetbrains.compose.resources.stringResource

private fun getLocalizedBreadcrumb(path: String, node: String?, isLtr: Boolean): String {
    return if (node == null) {
        path
    } else {
        if (isLtr) {
            // This locale reads left to right.
            "$path > $node"
        } else {
            // This locale reads right to left.
            "$node < $path"
        }
    }
}

data class SettingsData<T>(
    val title: String,
    val contents: List<Preference>,
    val navigation: T,
)

data class SearchResultItem<T>(
    val title: String,
    val breadcrumbs: String,
    val highlightKey: String,
    val navigation: T,
)

@Composable
fun <T> SettingSearchResults(
    searchKey: String,
    onItemClick: (SearchResultItem<T>) -> Unit,
    deferredItems: @Composable () -> ImmutableList<SettingsData<T>>,
    nestedScrollConnection: NestedScrollConnection,
    empty: @Composable () -> Unit
) {
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr

    // We want to retain the results as backpress should not re-calc it
    var result by retain<MutableState<PersistentList<SearchResultItem<T>>?>> {
        mutableStateOf(null)
    }

    var items by remember { mutableStateOf<ImmutableList<SettingsData<T>>>(persistentListOf()) }
    if (items.isEmpty() && searchKey.isNotEmpty()) {
        items = deferredItems()
    }
    // Audit-26 #73: targeted cache eviction — dropping the
    // cached items when the search clears means the next
    // search rebuilds titles in the current locale/account
    // instead of serving the first search's snapshot forever.
    if (searchKey.isEmpty() && items.isNotEmpty()) {
        items = persistentListOf()
    }

    // Audit-26 #73: flatten + lowercase ONCE into an index;
    // every keystroke used to re-walk all screens/groups and
    // case-insensitively scan every title/subtitle.
    val index = remember(items, isLtr) {
        items.flatMap { settingsData ->
            settingsData.contents
                .filter { it.enabled && it.title.isNotBlank() }
                .flatMap { p ->
                    when (p) {
                        is Preference.PreferenceGroup -> {
                            if (p.enabled) {
                                p.preferenceItems
                                    .filter { it.enabled && it.title.isNotBlank() }
                                    .map { p.title to it }
                            } else emptyList()
                        }
                        is Preference.PreferenceItem<*, *> -> listOf(null to p)
                    }
                }
                .filterNot { it.second is Preference.PreferenceItem.InfoPreference }
                .map { (categoryTitle, p) ->
                    Triple(
                        p.title.lowercase(),
                        p.subtitle?.lowercase(),
                        SearchResultItem(
                            navigation = settingsData.navigation,
                            title = p.title,
                            breadcrumbs = getLocalizedBreadcrumb(
                                path = settingsData.title,
                                node = categoryTitle,
                                isLtr = isLtr,
                            ),
                            highlightKey = p.title,
                        )
                    )
                }
        }
    }

    LaunchedEffect(searchKey, index) {
        if (searchKey.isEmpty()) {
            result = null
            return@LaunchedEffect
        }
        val needle = searchKey.lowercase()
        result = index.asSequence()
            .filter { (title, subtitle, _) ->
                needle in title || (subtitle != null && needle in subtitle)
            }
            .map { it.third }
            .take(10)
            .toPersistentList()
    }

    Crossfade(
        targetState = result,
        label = "results",
    ) {
        when {
            it == null -> empty()

            it.isEmpty() -> {
                Text(
                    text = stringResource(Res.string.no_results_found),
                    modifier = Modifier.secondaryItemAlpha().fillMaxWidth().padding(20.dp),
                    textAlign = TextAlign.Center
                )
            }

            else -> {
                Column(
                    modifier = Modifier
                        .nestedScroll(nestedScrollConnection)
                ) {
                    it.forEach { item ->
                        TextPreferenceWidget(
                            title = item.title,
                            subtitle = item.breadcrumbs,
                            onPreferenceClick = {
                                onItemClick(item)
                            }
                        )
                    }
                }
            }
        }
    }
}
