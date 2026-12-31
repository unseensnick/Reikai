package eu.kanade.presentation.manga.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import eu.kanade.tachiyomi.util.system.LocaleHelper
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.CheckBoxOutlineBlank
import mihon.icons.materialsymbols.roundedfilled.DisabledByDefault
import reikai.domain.chapter.hiddenLanguage
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.HeadingItem
import tachiyomi.presentation.core.components.material.TextButton
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun ScanlatorFilterDialog(
    availableScanlators: Set<String>,
    excludedScanlators: Set<String>,
    onDismissRequest: () -> Unit,
    onConfirm: (Set<String>) -> Unit,
    novel: Boolean = false, // RK: novel extensions call these translation groups
) {
    // An exclusion no chapter names on its own, like a joint credit stored whole before chapters listed their
    // scanlators, still filters chapters, so it is listed too
    val sortedAvailableScanlators = remember(availableScanlators, excludedScanlators) {
        // RK: languages are listed apart
        (availableScanlators + excludedScanlators).filter { hiddenLanguage(it) == null }.sortedWith(
            compareBy<String> { it.isEmpty() }.thenComparing(String.CASE_INSENSITIVE_ORDER),
        )
    }
    // RK --> offered only where there is a choice, or one is hidden already
    val languages = remember(availableScanlators, excludedScanlators) {
        (availableScanlators + excludedScanlators)
            .mapNotNull { entry -> hiddenLanguage(entry)?.let { entry to LocaleHelper.getLocalizedDisplayName(it) } }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.second })
            .takeIf { it.size > 1 || excludedScanlators.any { entry -> hiddenLanguage(entry) != null } }
            .orEmpty()
    }
    // RK <--
    val mutableExcludedScanlators = remember(excludedScanlators) { excludedScanlators.toMutableStateList() }
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            // RK
            Text(
                text = stringResource(
                    when {
                        languages.isEmpty() ->
                            if (novel) MR.strings.exclude_translation_groups else MR.strings.exclude_scanlators
                        novel -> MR.strings.exclude_translation_groups_and_languages
                        else -> MR.strings.exclude_scanlators_and_languages
                    },
                ),
            )
        },
        text = textFunc@{
            if (sortedAvailableScanlators.isEmpty() && languages.isEmpty()) { // RK: languages
                // RK: use the label the reader saw on the filter sheet
                val empty = if (novel) MR.strings.no_translation_groups_found else MR.strings.no_scanlators_found
                Text(text = stringResource(empty))
                return@textFunc
            }
            Box {
                val state = rememberLazyListState()
                LazyColumn(state = state) {
                    // RK --> each language, then the groups under a heading of their own
                    if (languages.isNotEmpty()) {
                        item { HeadingItem(MR.strings.language) }
                        items(languages) { (entry, name) ->
                            val hidden = entry in mutableExcludedScanlators
                            ExcludeRow(
                                excluded = hidden,
                                onClick = {
                                    if (hidden) {
                                        mutableExcludedScanlators.remove(entry)
                                    } else {
                                        mutableExcludedScanlators.add(entry)
                                    }
                                },
                            ) {
                                Text(
                                    text = name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(start = 24.dp),
                                )
                            }
                        }
                        item {
                            HeadingItem(if (novel) MR.strings.translation_group else MR.strings.scanlator)
                        }
                    }
                    // RK <--
                    sortedAvailableScanlators.forEach { scanlator ->
                        item {
                            val isExcluded = mutableExcludedScanlators.contains(scanlator)
                            // RK: the row is shared with the languages above
                            ExcludeRow(
                                excluded = isExcluded,
                                onClick = {
                                    if (isExcluded) {
                                        mutableExcludedScanlators.remove(scanlator)
                                    } else {
                                        mutableExcludedScanlators.add(scanlator)
                                    }
                                },
                            ) {
                                if (scanlator.isEmpty()) {
                                    Column(modifier = Modifier.padding(start = 24.dp)) {
                                        Text(
                                            text = stringResource(MR.strings.unknown),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontStyle = FontStyle.Italic,
                                        )
                                        Text(
                                            text = stringResource(MR.strings.scanlator_unknown_summary),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                } else {
                                    Text(
                                        text = scanlator,
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier = Modifier.padding(start = 24.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                if (state.canScrollBackward) HorizontalDivider(modifier = Modifier.align(Alignment.TopCenter))
                if (state.canScrollForward) HorizontalDivider(modifier = Modifier.align(Alignment.BottomCenter))
            }
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = true,
        ),
        confirmButton = {
            if (sortedAvailableScanlators.isEmpty() && languages.isEmpty()) { // RK: languages
                TextButton(onClick = onDismissRequest) {
                    Text(text = stringResource(MR.strings.action_cancel))
                }
            } else {
                FlowRow {
                    if (mutableExcludedScanlators.isEmpty()) {
                        TextButton(onClick = {
                            mutableExcludedScanlators.addAll(sortedAvailableScanlators) /* RK: groups only */
                        }) {
                            Text(text = stringResource(MR.strings.action_select_all))
                        }
                    } else {
                        TextButton(onClick = mutableExcludedScanlators::clear) {
                            Text(text = stringResource(MR.strings.action_reset))
                        }
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    TextButton(onClick = onDismissRequest) {
                        Text(text = stringResource(MR.strings.action_cancel))
                    }
                    TextButton(
                        onClick = {
                            onConfirm(mutableExcludedScanlators.toSet())
                            onDismissRequest()
                        },
                    ) {
                        Text(text = stringResource(MR.strings.action_ok))
                    }
                }
            }
        },
    )
}

// RK --> upstream's row, for a group or a language
@Composable
private fun ExcludeRow(excluded: Boolean, onClick: () -> Unit, label: @Composable RowScope.() -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clickable(onClick = onClick)
            .minimumInteractiveComponentSize()
            .clip(MaterialTheme.shapes.small)
            .fillMaxWidth()
            .padding(horizontal = MaterialTheme.padding.small),
    ) {
        Icon(
            imageVector = if (excluded) {
                MaterialSymbols.RoundedFilled.DisabledByDefault
            } else {
                MaterialSymbols.Rounded.CheckBoxOutlineBlank
            },
            tint = if (excluded) MaterialTheme.colorScheme.primary else LocalContentColor.current,
            contentDescription = null,
        )
        label()
    }
}
// RK <--
