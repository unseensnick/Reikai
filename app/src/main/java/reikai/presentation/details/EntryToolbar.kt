package reikai.presentation.details

import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.components.AppBarTitle
import eu.kanade.presentation.components.DownloadDropdownMenu
import eu.kanade.presentation.manga.DownloadAction
import mihon.icons.custommaterialsymbols.CustomMaterialSymbols
import mihon.icons.custommaterialsymbols.rounded.BookSmall
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.ArrowDownward
import mihon.icons.materialsymbols.rounded.ArrowUpward
import mihon.icons.materialsymbols.rounded.Download
import mihon.icons.materialsymbols.rounded.FilterList
import mihon.icons.materialsymbols.rounded.FlipToBack
import mihon.icons.materialsymbols.rounded.SelectAll
import mihon.icons.materialsymbols.roundedfilled.Visibility
import mihon.icons.materialsymbols.roundedfilled.VisibilityOff
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.theme.active

/**
 * Shared details toolbar for manga and novels: a Filter action tinted when a filter is active, the
 * Download menu, one overflow, and the action-mode select-all / invert / hide-or-unhide. Each per-type
 * capability is a nullable slot, so a content type lights up only what it supports and the two cannot
 * drift; a null callback hides its item. Title and background fade with scroll through the alpha
 * providers the details shell feeds.
 */
@Composable
fun EntryToolbar(
    title: String,
    hasFilters: Boolean,
    navigateUp: () -> Unit,
    onClickFilter: () -> Unit,
    onClickRefresh: () -> Unit,
    onClickEditCategory: (() -> Unit)?,
    onClickEditNotes: () -> Unit,
    onClickCharacters: () -> Unit,
    // The Translation page, non-null only while translation is on with an engine.
    onClickGlossary: (() -> Unit)? = null,
    // Puts a translated page back in the original, non-null only while the page's own line offers another button.
    onClickShowOriginal: (() -> Unit)? = null,
    // Translate downloaded, and in action mode the selected chapters' translation.
    chapterTranslation: DetailsChapterTranslation? = null,
    onClickShare: (() -> Unit)?,
    onClickManageSources: (() -> Unit)?,
    onClickMigrate: (() -> Unit)?,
    onClickDownload: ((DownloadAction) -> Unit)?,
    // Edit metadata, non-null only for an entry in the library.
    onClickEditInfo: (() -> Unit)? = null,
    // Gallery metadata viewer, non-null only for adult/metadata manga sources.
    onClickMetadataViewer: (() -> Unit)? = null,
    // Recommendations, non-null only when a manga's related suggestions are placed in this menu.
    onClickRecommendations: (() -> Unit)? = null,
    // Source settings, non-null only when the viewed source exposes any.
    onClickSourceSettings: (() -> Unit)? = null,
    // Clear downloads, non-null only when this entry has any and the source can hold them.
    onClickClearDownloads: (() -> Unit)? = null,
    // Open the download folder, gated the same way: there is nothing to open until something is there.
    onClickOpenFolder: (() -> Unit)? = null,
    // Search and word count over the chapter text on the device (downloads, or a local series' files), novel-only.
    onClickSearchText: (() -> Unit)? = null,
    onClickWordCount: (() -> Unit)? = null,
    onClickExport: (() -> Unit)? = null,
    // Reorder and rename a local series' volumes, non-null only while its list is split by volume.
    onClickReorderVolumes: (() -> Unit)? = null,
    // Join another local series as its volumes, or take a volume out into a series of its own.
    onClickAddVolumes: (() -> Unit)? = null,
    onClickSplitOut: (() -> Unit)? = null,
    // Names the files on disk after the series and its volumes.
    onClickRenameFiles: (() -> Unit)? = null,
    onClickDeleteVolumes: (() -> Unit)? = null,
    // Scroll to top / next unread / bottom, as icons or, with [jumpsInMenu], last in the overflow.
    jumps: ChapterJumps? = null,
    jumpsInMenu: Boolean = false,

    // For action mode
    // Correct chapter number, non-null only while exactly one chapter is selected.
    onCorrectChapterNumber: (() -> Unit)? = null,
    // Corrections to the duplicate rule, non-null only while the list shows duplicates.
    copyMarkActions: CopyMarkActions? = null,
    actionModeCounter: Int,
    onCancelActionMode: () -> Unit,
    onSelectAll: () -> Unit,
    onInvertSelection: () -> Unit,

    // Hide/unhide chapters.
    showHidden: Boolean,
    hasHiddenChapters: Boolean,
    allHiddenSelected: Boolean,
    onHide: () -> Unit,
    onUnhide: () -> Unit,
    onToggleShowHidden: () -> Unit,

    titleAlphaProvider: () -> Float,
    backgroundAlphaProvider: () -> Float,
    modifier: Modifier = Modifier,
) {
    val isActionMode = actionModeCounter > 0
    AppBar(
        titleContent = {
            if (isActionMode) {
                AppBarTitle(actionModeCounter.toString())
            } else {
                AppBarTitle(title, modifier = Modifier.alpha(titleAlphaProvider()))
            }
        },
        modifier = modifier,
        backgroundColor = MaterialTheme.colorScheme
            .surfaceColorAtElevation(3.dp)
            .copy(alpha = if (isActionMode) 1f else backgroundAlphaProvider()),
        navigateUp = navigateUp,
        actions = {
            var downloadExpanded by remember { mutableStateOf(false) }
            val filterTint = if (hasFilters) MaterialTheme.colorScheme.active else LocalContentColor.current
            AppBarActions(
                actions = buildList {
                    if (isActionMode) {
                        add(
                            AppBar.Action(
                                title = stringResource(MR.strings.action_select_all),
                                icon = MaterialSymbols.Rounded.SelectAll,
                                onClick = onSelectAll,
                            ),
                        )
                        add(
                            AppBar.Action(
                                title = stringResource(MR.strings.action_select_inverse),
                                icon = MaterialSymbols.Rounded.FlipToBack,
                                onClick = onInvertSelection,
                            ),
                        )
                        // Unhide only when every selected row is already hidden (reachable via the
                        // "Show hidden chapters" view); otherwise the action hides them. Same eye / eye-off
                        // icons as the category list (CategoryListItem).
                        if (allHiddenSelected) {
                            add(
                                AppBar.Action(
                                    title = stringResource(MR.strings.action_unhide),
                                    icon = MaterialSymbols.RoundedFilled.Visibility,
                                    onClick = onUnhide,
                                ),
                            )
                        } else {
                            add(
                                AppBar.Action(
                                    title = stringResource(MR.strings.action_hide),
                                    icon = MaterialSymbols.RoundedFilled.VisibilityOff,
                                    onClick = onHide,
                                ),
                            )
                        }
                        chapterTranslation?.let { translation ->
                            if (translation.translates) {
                                add(
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.translation_translate),
                                        onClick = { translation.translateSelected(false) },
                                    ),
                                )
                                add(
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.action_translate_again),
                                        onClick = { translation.translateSelected(true) },
                                    ),
                                )
                            }
                            add(
                                AppBar.OverflowAction(
                                    title = stringResource(MR.strings.action_delete_translation),
                                    onClick = translation.deleteSelected,
                                ),
                            )
                            translation.exportSelected?.let {
                                add(
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.action_export_translated_pages),
                                        onClick = it,
                                    ),
                                )
                            }
                        }
                        if (onCorrectChapterNumber != null) {
                            add(
                                AppBar.OverflowAction(
                                    title = stringResource(MR.strings.action_correct_chapter_number),
                                    onClick = onCorrectChapterNumber,
                                ),
                            )
                        }
                        copyMarkActions?.neverSkip?.let {
                            add(
                                AppBar.OverflowAction(
                                    title = stringResource(MR.strings.action_never_skip),
                                    onClick = it,
                                ),
                            )
                        }
                        copyMarkActions?.markAsCopies?.let {
                            add(
                                AppBar.OverflowAction(
                                    title = stringResource(MR.strings.action_mark_as_copies),
                                    onClick = it,
                                ),
                            )
                        }
                        copyMarkActions?.clear?.let {
                            add(
                                AppBar.OverflowAction(
                                    title = stringResource(MR.strings.action_clear_copy_mark),
                                    onClick = it,
                                ),
                            )
                        }
                        return@buildList
                    }
                    if (onClickDownload != null) {
                        add(
                            AppBar.Action(
                                title = stringResource(MR.strings.manga_download),
                                icon = MaterialSymbols.Rounded.Download,
                                onClick = { downloadExpanded = !downloadExpanded },
                                menu = {
                                    DownloadDropdownMenu(
                                        expanded = downloadExpanded,
                                        onDismissRequest = { downloadExpanded = false },
                                        onDownloadClicked = onClickDownload,
                                    )
                                },
                            ),
                        )
                    }
                    if (jumps != null && !jumpsInMenu) {
                        add(
                            AppBar.Action(
                                title = stringResource(MR.strings.action_scroll_to_top),
                                icon = MaterialSymbols.Rounded.ArrowUpward,
                                onClick = jumps.toTop,
                            ),
                        )
                        add(
                            AppBar.Action(
                                title = stringResource(MR.strings.action_scroll_to_next_unread),
                                icon = CustomMaterialSymbols.Rounded.BookSmall,
                                onClick = jumps.toNextUnread,
                            ),
                        )
                        add(
                            AppBar.Action(
                                title = stringResource(MR.strings.action_scroll_to_bottom),
                                icon = MaterialSymbols.Rounded.ArrowDownward,
                                onClick = jumps.toBottom,
                            ),
                        )
                    }
                    add(
                        AppBar.Action(
                            title = stringResource(MR.strings.action_filter),
                            icon = MaterialSymbols.Rounded.FilterList,
                            iconTint = filterTint,
                            onClick = onClickFilter,
                        ),
                    )
                    // Overflow order (both types): Refresh, Edit categories, Edit info, Migrate, Manage
                    // sources, Notes, Characters, Share, Gallery info, Search downloaded chapters, Word count, Reorder
                    // volumes, Add volumes, Split out, Delete volumes, Rename files, Export, Open folder,
                    // Clear downloads, Source settings, Recommendations, Show/Hide hidden, then the scroll
                    // actions when they sit here. Each is gated on its callback.
                    add(
                        AppBar.OverflowAction(
                            title = stringResource(MR.strings.action_webview_refresh),
                            onClick = onClickRefresh,
                        ),
                    )
                    if (onClickEditCategory != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_edit_categories),
                                onClick = onClickEditCategory,
                            ),
                        )
                    }
                    if (onClickEditInfo != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_edit_info),
                                onClick = onClickEditInfo,
                            ),
                        )
                    }
                    if (onClickMigrate != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_migrate),
                                onClick = onClickMigrate,
                            ),
                        )
                    }
                    if (onClickManageSources != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_manage_sources),
                                onClick = onClickManageSources,
                            ),
                        )
                    }
                    add(
                        AppBar.OverflowAction(
                            title = stringResource(MR.strings.action_notes),
                            onClick = onClickEditNotes,
                        ),
                    )
                    add(
                        AppBar.OverflowAction(
                            title = stringResource(MR.strings.action_characters),
                            onClick = onClickCharacters,
                        ),
                    )
                    if (onClickGlossary != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_translation),
                                onClick = onClickGlossary,
                            ),
                        )
                    }
                    chapterTranslation?.takeIf { it.translates }?.translateDownloaded?.let {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_translate_downloaded),
                                onClick = it,
                            ),
                        )
                    }
                    if (onClickShowOriginal != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.translation_show_original),
                                onClick = onClickShowOriginal,
                            ),
                        )
                    }
                    if (onClickShare != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_share),
                                onClick = onClickShare,
                            ),
                        )
                    }
                    if (onClickMetadataViewer != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_metadata_viewer),
                                onClick = onClickMetadataViewer,
                            ),
                        )
                    }
                    if (onClickSearchText != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_search_chapter_text),
                                onClick = onClickSearchText,
                            ),
                        )
                    }
                    if (onClickWordCount != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_word_count),
                                onClick = onClickWordCount,
                            ),
                        )
                    }
                    if (onClickReorderVolumes != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_reorder_volumes),
                                onClick = onClickReorderVolumes,
                            ),
                        )
                    }
                    if (onClickAddVolumes != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_add_volumes),
                                onClick = onClickAddVolumes,
                            ),
                        )
                    }
                    if (onClickSplitOut != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_split_out_volume),
                                onClick = onClickSplitOut,
                            ),
                        )
                    }
                    if (onClickDeleteVolumes != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_delete_volumes),
                                onClick = onClickDeleteVolumes,
                            ),
                        )
                    }
                    if (onClickRenameFiles != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_rename_files),
                                onClick = onClickRenameFiles,
                            ),
                        )
                    }
                    if (onClickExport != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_export_epub),
                                onClick = onClickExport,
                            ),
                        )
                    }
                    if (onClickOpenFolder != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_open_folder),
                                onClick = onClickOpenFolder,
                            ),
                        )
                    }
                    if (onClickClearDownloads != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_clear_downloads),
                                onClick = onClickClearDownloads,
                            ),
                        )
                    }
                    if (onClickSourceSettings != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.source_settings),
                                onClick = onClickSourceSettings,
                            ),
                        )
                    }
                    if (onClickRecommendations != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.pref_recommendations),
                                onClick = onClickRecommendations,
                            ),
                        )
                    }
                    if (hasHiddenChapters || showHidden) {
                        add(
                            AppBar.OverflowAction(
                                title = if (showHidden) {
                                    stringResource(MR.strings.action_hide_hidden_chapters)
                                } else {
                                    stringResource(MR.strings.action_show_hidden_chapters)
                                },
                                onClick = onToggleShowHidden,
                            ),
                        )
                    }
                    if (jumps != null && jumpsInMenu) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_scroll_to_top),
                                onClick = jumps.toTop,
                            ),
                        )
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_scroll_to_next_unread),
                                onClick = jumps.toNextUnread,
                            ),
                        )
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_scroll_to_bottom),
                                onClick = jumps.toBottom,
                            ),
                        )
                    }
                },
            )
        },
        isActionMode = isActionMode,
        onCancelActionMode = onCancelActionMode,
    )
}

/** The selection's corrections to the duplicate rule; each is null where it would change nothing. */
@Immutable
data class CopyMarkActions(
    val neverSkip: (() -> Unit)?,
    val markAsCopies: (() -> Unit)?,
    val clear: (() -> Unit)?,
)
