package reikai.presentation.browse.globalsearch

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavKey
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.browse.components.GlobalSearchToolbar
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.GlobalSearchViewModel
import kotlinx.serialization.Serializable
import mihon.core.navigation.LocalNavigator
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.TravelExplore
import reikai.domain.library.ContentType
import reikai.domain.library.labelRes
import reikai.presentation.browse.EntryAddDialogs
import reikai.presentation.browse.SearchResultSection
import reikai.presentation.browse.catalogue.EntryBrowseRow
import reikai.presentation.browse.catalogue.EntryCatalogueRoute
import reikai.presentation.browse.rememberEntryGestures
import reikai.presentation.browse.rememberMixedBulkSelection
import reikai.presentation.browse.startAdd
import reikai.presentation.components.HeaderTabRow
import reikai.presentation.components.listsBothTypes
import reikai.presentation.components.rememberChipListState
import reikai.presentation.components.showsBothTypes
import reikai.presentation.details.detailsRoute
import reikai.presentation.details.rememberDetailsOpener
import reikai.presentation.novel.globalsearch.NovelGlobalSearchViewModel
import reikai.presentation.translate.BrowseTitlesModel
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.EmptyScreenAction
import tachiyomi.presentation.core.screens.LoadingScreen

/**
 * One cross-source search over both content types, with the content-type chip as a predicate over
 * the results rather than a switch between two screens.
 *
 * The query, which sources it covers, the order results land in and how many run at once live in
 * [GlobalSearchEngine]; this draws what it is given and routes a tap. A long press goes to the result's
 * own content type's add flow, whose questions the shared [EntryAddDialogs] draw.
 */
@Serializable
data class EntryGlobalSearchRoute(
    val searchQuery: String = "",
    val extensionFilter: String? = null,
    /**
     * The content type to search, when the caller already knows it: searching from a manga or a
     * novel searches that kind. Null opens on the Browse chip, which is what Browse itself wants.
     */
    val scopedContentType: ContentType? = null,
    /** The sources to cover for this search only, never remembered; null opens on the ones last chosen. */
    val sourceFilter: SearchSourceFilter? = null,
) : NavKey

@Composable
fun EntryGlobalSearchScreen(
    searchQuery: String,
    extensionFilter: String?,
    scopedContentType: ContentType?,
    sourceFilter: SearchSourceFilter?,
) {
    val navigator = LocalNavigator.current
    val opener = rememberDetailsOpener()
    val mangaModel = assistedMetroViewModel<GlobalSearchViewModel, GlobalSearchViewModel.Factory> {
        create(initialExtensionFilter = extensionFilter)
    }
    val novelModel = metroViewModel<NovelGlobalSearchViewModel>()
    val providers = remember(mangaModel, novelModel) {
        listOf(MangaGlobalSearchProvider(mangaModel), NovelGlobalSearchProvider(novelModel))
    }
    val engine = assistedMetroViewModel<GlobalSearchEngine, GlobalSearchEngine.Factory> {
        // A deep link names one extension, so every source of it is in scope whether or not it is
        // pinned. Handed in for this search only, so it never replaces the filter you last chose.
        val filter = sourceFilter ?: SearchSourceFilter.All.takeUnless { extensionFilter.isNullOrEmpty() }
        create(providers, searchQuery, scopedContentType, filter)
    }
    val state by engine.state.collectAsStateWithLifecycle()
    val titlesModel = metroViewModel<BrowseTitlesModel>()
    val titles by titlesModel.titles.collectAsState()

    val selection = rememberMixedBulkSelection()
    BackHandler(enabled = selection.selectionMode) { selection.clear() }

    // A deep link naming one extension and matching one entry opens it rather than showing a
    // list of one.
    var showSingleLoadingScreen by remember {
        mutableStateOf(searchQuery.isNotEmpty() && !extensionFilter.isNullOrEmpty())
    }
    if (showSingleLoadingScreen) {
        LoadingScreen()
        // Waits on the search itself, never on the rows being non-empty: a filter naming an
        // extension that is not installed matches no source at all, and treating that as
        // "still loading" left this spinning with no way back but the system gesture.
        LaunchedEffect(state.rows, state.searched) {
            if (!state.searched) return@LaunchedEffect
            val only = state.rows.singleOrNull()
            when (val result = only?.state) {
                is EntrySearchState.Loading -> return@LaunchedEffect
                is EntrySearchState.Success -> {
                    val entry = result.entries.singleOrNull()
                    if (entry == null) {
                        showSingleLoadingScreen = false
                    } else {
                        // Through the opener, so a novel that cannot be stored says so as a tap on it would.
                        opener.open(navigator::replace, afterFailure = { showSingleLoadingScreen = false }) {
                            entry.detailsRoute(only.key, it)
                        }
                    }
                }
                else -> showSingleLoadingScreen = false
            }
        }
        return
    }

    Scaffold(
        topBar = { _ ->
            GlobalSearchToolbar(
                searchQuery = state.query,
                progress = state.progress,
                total = state.total,
                navigateUp = navigator::pop,
                onChangeSearchQuery = engine::updateQuery,
                onSearch = engine::search,
                hideSourceFilter = false,
                sourceFilter = state.sourceFilter,
                onChangeSearchFilter = engine::setSourceFilter,
                onlyShowHasResults = state.onlyShowHasResults,
                onToggleResults = engine::toggleHasResults,
                onToggleSelectionMode = {
                    if (selection.selectionMode) selection.clear() else selection.start()
                },
                selectionMode = selection.selectionMode,
                selectedCount = selection.count,
                selectionTitle = selection.title(),
                onClickClearSelection = selection::clear,
                onSelectAll = { selection.selectAll(state.visibleRows) },
                onReverseSelection = { selection.invert(state.visibleRows) },
                onChangeCategoryClick = selection::add,
                tabs = {
                    if (showsBothTypes()) {
                        HeaderTabRow(
                            items = ContentType.entries,
                            selected = state.contentType,
                            label = ContentType::labelRes,
                            // A flip drops the selection: the picks it would hide would still count on
                            // the bar and reach the add.
                            onSelect = { if (engine.setContentType(it)) selection.clear() },
                        )
                    }
                },
            )
        },
    ) { contentPadding ->
        when (state.emptyReason) {
            GlobalSearchEngine.EmptyReason.NoPinnedSources -> {
                EmptyScreen(
                    stringRes = MR.strings.no_pinned_sources,
                    modifier = Modifier.padding(contentPadding),
                    actions = listOf(
                        EmptyScreenAction(MR.strings.all_sources, MaterialSymbols.Rounded.TravelExplore) {
                            engine.setSourceFilter(SearchSourceFilter.All)
                        },
                    ),
                )
                return@Scaffold
            }
            GlobalSearchEngine.EmptyReason.NoResults -> {
                EmptyScreen(MR.strings.no_results_found, modifier = Modifier.padding(contentPadding))
                return@Scaffold
            }
            null -> Unit
        }
        LazyColumn(state = rememberChipListState(state.contentType), contentPadding = contentPadding) {
            items(state.visibleRows.size, key = { state.visibleRows[it].key.toString() }) { index ->
                val row = state.visibleRows[index]
                val gestures = rememberEntryGestures(
                    choose = { entry: EntryBrowseRow -> selection.toggle(entry, row.key) }
                        .takeIf { selection.selectionMode },
                    open = { entry: EntryBrowseRow -> opener.open(entry, row.key) },
                    add = { entry: EntryBrowseRow ->
                        entry.startAdd(row.key, mangaModel.addFlow, novelModel.addFlow)
                    },
                )
                SearchResultSection(
                    // Sections re-sort as each source lands, so they slide rather than jump.
                    modifier = Modifier.animateItem(),
                    row = row,
                    // Only on All, where the rows are interleaved and nothing else says which
                    // kind a source is. The Browse lists badge their rows on the same rule.
                    showContentType = state.contentType.listsBothTypes,
                    showsFormat = state.showsFormat,
                    selectedKeys = selection.selectedKeys,
                    onClickSource = { navigator.push(EntryCatalogueRoute(row.key, state.query)) },
                    gestures = gestures,
                    titles = titles,
                    onTitleShown = titlesModel::shown,
                )
            }
        }
    }

    EntryAddDialogs(mangaModel.addFlow)
    EntryAddDialogs(novelModel.addFlow)
    selection.Dialogs()
}
