package reikai.presentation.browse.catalogue

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.itemKey
import eu.kanade.presentation.browse.components.BrowseSourceEHentaiList
import eu.kanade.presentation.browse.components.BrowseSourceLoadingItem
import eu.kanade.presentation.library.components.CommonMangaItemDefaults
import eu.kanade.tachiyomi.network.interceptor.cloudflareBlockedUrl
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.Help
import mihon.icons.materialsymbols.rounded.Add
import mihon.icons.materialsymbols.rounded.Public
import mihon.icons.materialsymbols.rounded.Refresh
import reikai.presentation.browse.EntryBrowseGridCell
import reikai.presentation.browse.EntryCellHaptics
import reikai.presentation.browse.EntryGestures
import reikai.presentation.browse.sourceFailureMessage
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.library.model.LibraryDisplayMode
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.EmptyScreenAction
import tachiyomi.presentation.core.screens.LoadingScreen
import tachiyomi.presentation.core.util.plus

/** A local source's own actions, both types' alike: adding files, and the guide to laying them out. */
class LocalSourceActions(val onImport: () -> Unit, val onGuide: () -> Unit)

private fun LazyPagingItems<*>.loadErrorState(): LoadState? =
    loadState.refresh.takeIf { it is LoadState.Error } ?: loadState.append.takeIf { it is LoadState.Error }

/**
 * The page a Cloudflare challenge blocked the listing on, a first page or a later one, for Open in
 * WebView: a source root is often not challenged at all, so opening that leaves nothing to solve.
 */
fun LazyPagingItems<*>.challengeUrl(): String? =
    (loadErrorState() as? LoadState.Error)?.error?.cloudflareBlockedUrl()

/**
 * The one catalogue body, for a manga source and a light-novel source alike: the loading, empty and
 * fetch-error states, then the results in whichever layout [rowStyle] asks for. Both catalogues used
 * to carry their own copy of all of it, which is how novels ended up ignoring the column preference.
 *
 * [localSource] replaces the whole empty-state action set when present, the way upstream points a
 * reader at the local-source guide instead of offering a retry there is nothing to retry.
 */
@Composable
fun EntryBrowseCatalogue(
    rows: LazyPagingItems<EntryBrowseRow>,
    rowStyle: EntryBrowseRowStyle,
    selectedKeys: Set<String>,
    snackbarHostState: SnackbarHostState,
    contentPadding: PaddingValues,
    // Null hides that empty-state action, for a listing with no page or source guide behind it.
    onWebViewClick: ((challengeUrl: String?) -> Unit)?,
    onHelpClick: (() -> Unit)?,
    gestures: EntryGestures<EntryBrowseRow>,
    localSource: LocalSourceActions? = null,
    /** Titles translated for display, by row key, and the report of a row coming on screen. */
    titles: Map<String, String> = emptyMap(),
    onTitleShown: (key: String, title: String) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current

    val errorState = rows.loadErrorState()
    val challengeUrl = rows.challengeUrl()

    // Indefinite: a fetch error stays until it is dismissed or retried. Raised only once results are
    // already on screen; an empty listing routes the same error through the empty state below.
    LaunchedEffect(errorState) {
        if (rows.itemCount > 0 && errorState is LoadState.Error) {
            val result = snackbarHostState.showSnackbar(
                message = with(context) { errorState.error.sourceFailureMessage },
                actionLabel = context.stringResource(MR.strings.action_retry),
                duration = SnackbarDuration.Indefinite,
            )
            when (result) {
                SnackbarResult.Dismissed -> snackbarHostState.currentSnackbarData?.dismiss()
                SnackbarResult.ActionPerformed -> rows.retry()
            }
        }
    }

    if (rows.itemCount == 0 && rows.loadState.refresh is LoadState.Loading) {
        LoadingScreen(Modifier.padding(contentPadding))
        return
    }

    if (rows.itemCount == 0) {
        EmptyScreen(
            modifier = Modifier.padding(contentPadding),
            message = (errorState as? LoadState.Error)
                ?.let { with(context) { it.error.sourceFailureMessage } }
                ?: stringResource(MR.strings.no_results_found),
            // A local source lists nothing until files are added, so adding them comes first.
            actions = localSource?.let {
                listOf(
                    EmptyScreenAction(MR.strings.local_import_title, MaterialSymbols.Rounded.Add, it.onImport),
                    EmptyScreenAction(MR.strings.local_source_help_guide, HelpIcon, it.onGuide),
                )
            } ?: listOfNotNull(
                EmptyScreenAction(MR.strings.action_retry, MaterialSymbols.Rounded.Refresh, rows::refresh),
                onWebViewClick?.let {
                    EmptyScreenAction(MR.strings.action_open_in_web_view, MaterialSymbols.Rounded.Public) {
                        it(challengeUrl)
                    }
                },
                onHelpClick?.let { EmptyScreenAction(MR.strings.label_help, HelpIcon, it) },
            ),
        )
        return
    }

    EntryCellHaptics(gestures) {
        when (rowStyle) {
            // The adult-source layout brings its own rows and reads the gallery metadata off the payload,
            // which only the manga adapter puts there. Reached only when that adapter asks for it.
            EntryBrowseRowStyle.Gallery -> BrowseSourceEHentaiList(
                rows = rows,
                contentPadding = contentPadding,
                selectedKeys = selectedKeys,
                onClick = gestures.onClick,
                onLongClick = gestures.onLongClick,
                titles = titles,
                onTitleShown = onTitleShown,
            )
            is EntryBrowseRowStyle.Standard -> StandardRows(
                rows = rows,
                displayMode = rowStyle.displayMode,
                columns = rowStyle.columns,
                selectedKeys = selectedKeys,
                contentPadding = contentPadding,
                onClick = gestures.onClick,
                onLongClick = gestures.onLongClick,
                titles = titles,
                onTitleShown = onTitleShown,
            )
        }
    }
}

/** A row's title as every layout draws it: translated where [titles] has it, and reported once it is on screen. */
@Composable
internal fun shownTitle(
    key: String,
    title: String,
    titles: Map<String, String>,
    onTitleShown: (key: String, title: String) -> Unit,
): String {
    // By title as well, so a row whose title changes on screen is asked for the new one
    LaunchedEffect(key, title) { onTitleShown(key, title) }
    return titles[key] ?: title
}

@Composable
private fun StandardRows(
    rows: LazyPagingItems<EntryBrowseRow>,
    displayMode: LibraryDisplayMode,
    columns: BrowseColumns,
    selectedKeys: Set<String>,
    contentPadding: PaddingValues,
    onClick: (EntryBrowseRow) -> Unit,
    onLongClick: (EntryBrowseRow) -> Unit,
    titles: Map<String, String>,
    onTitleShown: (key: String, title: String) -> Unit,
) {
    val cell: @Composable (Int) -> Unit = { index ->
        val row = rows[index]
        if (row != null) {
            val content by row.content.collectAsState()
            val title = shownTitle(row.key, content.ui.title, titles, onTitleShown)
            EntryBrowseGridCell(
                ui = if (title == content.ui.title) content.ui else content.ui.copy(title = title),
                displayMode = displayMode,
                onClick = { onClick(row) },
                onLongClick = { onLongClick(row) },
                isSelected = row.key in selectedKeys,
            )
        }
    }

    if (displayMode == LibraryDisplayMode.List) {
        LazyColumn(contentPadding = contentPadding + PaddingValues(vertical = 8.dp)) {
            if (rows.loadState.prepend is LoadState.Loading) item { BrowseSourceLoadingItem() }
            items(count = rows.itemCount, key = rows.itemKey { it.key }) { cell(it) }
            if (rows.isAppending) item { BrowseSourceLoadingItem() }
        }
        return
    }

    LazyVerticalGrid(
        columns = columns.gridCells(
            isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE,
        ),
        contentPadding = contentPadding + PaddingValues(8.dp),
        verticalArrangement = Arrangement.spacedBy(CommonMangaItemDefaults.GridVerticalSpacer),
        horizontalArrangement = Arrangement.spacedBy(CommonMangaItemDefaults.GridHorizontalSpacer),
    ) {
        if (rows.loadState.prepend is LoadState.Loading) {
            item(span = { GridItemSpan(maxLineSpan) }) { BrowseSourceLoadingItem() }
        }
        items(count = rows.itemCount, key = rows.itemKey { it.key }) { cell(it) }
        if (rows.isAppending) {
            item(span = { GridItemSpan(maxLineSpan) }) { BrowseSourceLoadingItem() }
        }
    }
}

private val LazyPagingItems<*>.isAppending: Boolean
    get() = loadState.refresh is LoadState.Loading || loadState.append is LoadState.Loading

private val HelpIcon = MaterialSymbols.AutoMirroredRounded.Help
