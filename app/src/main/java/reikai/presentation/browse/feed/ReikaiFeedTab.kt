package reikai.presentation.browse.feed

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.TabContent
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import mihon.core.navigation.LocalNavigator
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.Sort
import mihon.icons.materialsymbols.rounded.Add
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.SelectAll
import reikai.presentation.browse.EntryAddDialogs
import reikai.presentation.browse.MixedBulkSelection
import reikai.presentation.browse.SearchResultSection
import reikai.presentation.browse.catalogue.EntryBrowseListing
import reikai.presentation.browse.catalogue.EntryBrowseRow
import reikai.presentation.browse.catalogue.EntryCatalogueRoute
import reikai.presentation.browse.components.BulkSelectionToolbar
import reikai.presentation.browse.globalsearch.EntrySearchState
import reikai.presentation.browse.rememberEntryGestures
import reikai.presentation.browse.rememberMixedBulkSelection
import reikai.presentation.browse.startAdd
import reikai.presentation.details.rememberDetailsOpener
import reikai.presentation.translate.BrowseTitlesModel
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.PullRefresh
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.LoadingScreen

/**
 * Browse's Feed tab: a row per source the reader added, each showing what that source has right now.
 * One screen for both content types, over the same row fill the global search uses.
 */
@Composable
fun reikaiFeedTab(): TabContent {
    val model = metroViewModel<FeedViewModel>()
    val state by model.state.collectAsStateWithLifecycle()

    // Reordering is a mode over the same rows rather than a screen of its own, because the resolved
    // rows live on this model and a pushed screen gets its own store, so it would resolve them again.
    var reordering by rememberSaveable { mutableStateOf(false) }
    // Nothing left to arrange, so nothing to keep the mode open for. In an effect rather than inline:
    // writing state during composition that the same composition reads is what loops it.
    LaunchedEffect(state.entries.size) { if (state.entries.size < 2) reordering = false }

    val selection = rememberMixedBulkSelection()

    return TabContent(
        titleRes = MR.strings.label_feed,
        actionModeToolbar = if (!selection.selectionMode) {
            null
        } else {
            {
                BulkSelectionToolbar(
                    selectedCount = selection.count,
                    title = selection.title(),
                    onClickClearSelection = selection::clear,
                    onChangeCategoryClick = selection::add,
                    onSelectAll = { selection.selectAll(state.entries.map { it.row }) },
                    onReverseSelection = { selection.invert(state.entries.map { it.row }) },
                )
            }
        },
        actions = if (reordering) {
            listOf(
                AppBar.Action(
                    title = stringResource(MR.strings.action_done_reordering),
                    icon = MaterialSymbols.Rounded.Close,
                    onClick = { reordering = false },
                ),
            )
        } else {
            listOfNotNull(
                AppBar.Action(
                    title = stringResource(MR.strings.action_add_to_feed),
                    icon = MaterialSymbols.Rounded.Add,
                    onClick = model::openAddDialog,
                ),
                AppBar.Action(
                    title = stringResource(MR.strings.action_reorder_feed),
                    icon = MaterialSymbols.AutoMirroredRounded.Sort,
                    onClick = { reordering = true },
                ).takeIf { state.entries.size > 1 },
                AppBar.Action(
                    title = stringResource(MR.strings.action_bulk_select),
                    icon = MaterialSymbols.Rounded.SelectAll,
                    onClick = selection::start,
                ).takeIf { state.entries.isNotEmpty() },
            )
        },
        content = { contentPadding, _ ->
            BackHandler(enabled = reordering || selection.selectionMode) {
                if (selection.selectionMode) selection.clear() else reordering = false
            }
            Crossfade(targetState = reordering, label = "feed_reorder") { showOrder ->
                if (showOrder) {
                    FeedOrderList(
                        entries = state.entries,
                        onReorder = model::reorder,
                        contentPadding = contentPadding,
                    )
                } else {
                    FeedContent(
                        state = state,
                        model = model,
                        contentPadding = contentPadding,
                        selection = selection,
                    )
                }
            }
            selection.Dialogs()
        },
    )
}

@Composable
private fun FeedContent(
    state: FeedState,
    model: FeedViewModel,
    contentPadding: PaddingValues,
    selection: MixedBulkSelection,
) {
    val navigator = LocalNavigator.current
    val opener = rememberDetailsOpener()
    val titlesModel = metroViewModel<BrowseTitlesModel>()
    val titles by titlesModel.titles.collectAsState()

    // Held by hand rather than derived from the rows: the rows only turn to loading a frame after the
    // gesture ends, by which time the indicator has already retracted. Cleared once they settle, with
    // a floor so a refetch the network answers instantly still shows something happened.
    var pulled by remember { mutableStateOf(false) }
    LaunchedEffect(pulled) {
        if (!pulled) return@LaunchedEffect
        delay(400)
        model.state.first { feed -> feed.entries.none { it.row.state is EntrySearchState.Loading } }
        pulled = false
    }

    when {
        !state.loaded -> LoadingScreen(Modifier.padding(contentPadding))
        state.entries.isEmpty() -> EmptyScreen(
            stringRes = MR.strings.feed_empty,
            modifier = Modifier.padding(contentPadding),
        )
        else -> PullRefresh(
            refreshing = pulled,
            onRefresh = {
                pulled = true
                model.refresh()
            },
            enabled = true,
            // Without this the spinner draws behind the toolbar, where a pull looks like nothing.
            indicatorPadding = contentPadding,
        ) {
            LazyColumn(contentPadding = contentPadding) {
                items(state.entries.size, key = { state.entries[it].feedId }) { index ->
                    val entry = state.entries[index]
                    val gestures = rememberEntryGestures(
                        choose = { result: EntryBrowseRow -> selection.toggle(result, entry.row.key) }
                            .takeIf { selection.selectionMode },
                        open = { result: EntryBrowseRow -> opener.open(result, entry.row.key) },
                        add = { result: EntryBrowseRow ->
                            result.startAdd(entry.row.key, model.mangaAddFlow, model.novelAddFlow)
                        },
                    )
                    SearchResultSection(
                        row = entry.row,
                        // A saved-search row is titled by the search, so its source has to be said
                        // here or two rows on one source read as the same thing.
                        subtitle = entry.sourceName.takeIf { entry.savedSearch != null },
                        showContentType = true,
                        showsFormat = state.showsFormat,
                        selectedKeys = selection.selectedKeys,
                        onClickSource = {
                            navigator.push(
                                EntryCatalogueRoute(
                                    sourceKey = entry.row.key,
                                    // Where the row's own results came from, so opening it shows
                                    // more of the same rather than an unrelated listing.
                                    startLatest =
                                    entry.savedSearch == null && entry.listing == EntryBrowseListing.Latest,
                                    savedSearchId = entry.savedSearch?.id,
                                ),
                            )
                        },
                        // Removing a row mid-selection would take entries out from under it, so
                        // while selecting the heading does nothing.
                        onLongClickSource = { model.confirmRemove(entry) }.takeIf { !selection.selectionMode },
                        gestures = gestures,
                        titles = titles,
                        onTitleShown = titlesModel::shown,
                    )
                }
            }
        }
    }

    FeedDialogs(state.dialog, model)
    EntryAddDialogs(model.mangaAddFlow)
    EntryAddDialogs(model.novelAddFlow)
}

@Composable
private fun FeedDialogs(dialog: FeedDialog?, model: FeedViewModel) {
    when (dialog) {
        null -> Unit
        is FeedDialog.PickSource -> FeedSourcePickerDialog(
            sources = dialog.sources,
            onDismissRequest = model::dismissDialog,
            onPick = model::pickSource,
        )
        is FeedDialog.PickSearch -> FeedSearchPickerDialog(
            source = dialog.source,
            searches = dialog.searches,
            listing = dialog.listing,
            onDismissRequest = model::dismissDialog,
            onPick = { search -> model.add(dialog.source, search) },
        )
        is FeedDialog.Remove -> FeedRemoveDialog(
            name = dialog.entry.row.name,
            onDismissRequest = model::dismissDialog,
            onRemove = { model.remove(dialog.entry) },
        )
        FeedDialog.TooManyRows -> FeedFullDialog(onDismissRequest = model::dismissDialog)
    }
}
