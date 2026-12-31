package reikai.presentation.novel.details

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavKey
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.presentation.category.components.ChangeCategoryDialog
import eu.kanade.presentation.theme.TachiyomiTheme
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.util.system.launchOrToast
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import mihon.app.di.appGraph
import mihon.core.navigation.CategoryRoute
import mihon.core.navigation.LocalAssistUrl
import mihon.core.navigation.LocalNavigator
import mihon.presentation.core.util.isTabletUi
import reikai.data.local.LocalImport
import reikai.data.novel.expectedNextUpdate
import reikai.domain.entry.EntryId
import reikai.domain.library.ContentType
import reikai.domain.library.StoredType
import reikai.domain.library.tagAliasesFlow
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelWithChapterCount
import reikai.domain.novel.model.asNovelCover
import reikai.domain.novel.model.withCustomInfo
import reikai.domain.source.SourceKey
import reikai.navigation.ReaderReturn
import reikai.novel.export.EpubRun
import reikai.novel.export.EpubTextMode
import reikai.novel.export.bookTitle
import reikai.novel.export.epubFileName
import reikai.novel.source.NovelSettings
import reikai.presentation.browse.components.EntryDuplicateDialog
import reikai.presentation.browse.components.toDuplicateCard
import reikai.presentation.browse.source.preferencesRoute
import reikai.presentation.details.DETAILS_ADAPTER_KEY
import reikai.presentation.details.DetailsViewedSource
import reikai.presentation.details.EntryDetailsContent
import reikai.presentation.details.EntryDetailsDialog
import reikai.presentation.details.EntryDetailsDialogHost
import reikai.presentation.details.EntryDetailsNavigation
import reikai.presentation.details.EntryDetailsNotLoaded
import reikai.presentation.details.EntryDetailsScreenState
import reikai.presentation.details.EntryEditInfoUi
import reikai.presentation.details.NovelEntryAdapter
import reikai.presentation.details.chapterToOpen
import reikai.presentation.details.detailsDuplicateMarking
import reikai.presentation.details.detailsRoute
import reikai.presentation.details.detailsSettings
import reikai.presentation.details.detailsVolumeMoves
import reikai.presentation.details.editInfoDialog
import reikai.presentation.details.keptForScreen
import reikai.presentation.details.openDownloadFolder
import reikai.presentation.details.rememberDetailsLeave
import reikai.presentation.migrate.flow.EntryMigrateFor
import reikai.presentation.novel.browse.NovelSourceSettingsSheet
import reikai.presentation.novel.search.NovelChapterSearchRoute
import reikai.presentation.reader.novelResumeIntent
import reikai.presentation.translate.ChapterTranslationDialogs
import reikai.presentation.translate.ExportAskDialog
import reikai.presentation.translate.detailsTranslationSetup
import reikai.translate.Payees
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * Light-novel details screen, the novel twin of `MangaScreen`, pinned by [EntryDetailsContent]. Builds a
 * [NovelEntryAdapter] over the novel model and delegates the whole body to the shared content, so a
 * details change is written once and reaches both content types. Only novel-specific navigation (the
 * reader, the page selector, chapter text search) and the per-type dialogs live here; the shared dialogs go through
 * [EntryDetailsDialogHost].
 */
@Serializable
data class NovelRoute(
    val novelId: Long,
    // Opened from a source listing: starts the synopsis expanded, and closes when incognito ends.
    val fromSource: Boolean = false,
    val readerReturn: ReaderReturn? = null,
) : NavKey

@Composable
fun NovelScreen(novelId: Long, fromSource: Boolean, readerReturn: ReaderReturn? = null) {
    val navigator = LocalNavigator.current
    val setAssistUrl = LocalAssistUrl.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // One setup for the page: the toolbar's Translate entry and the export dialog's translated modes
    val translationSetup = detailsTranslationSetup()
    val leave = rememberDetailsLeave(EntryId.Novel(novelId).detailsRoute(fromSource, readerReturn), readerReturn)
    val viewModel = assistedMetroViewModel<NovelDetailsViewModel, NovelDetailsViewModel.Factory> {
        create(novelId = novelId, isFromSource = fromSource)
    }
    // Lifecycle-aware so collection pauses when the screen is not resumed (parity with MangaScreen).
    val state by viewModel.state.collectAsStateWithLifecycle()
    val coverViewModelFactory = remember { context.appGraph.novelCoverViewModelFactory }
    val adapter = remember(viewModel) {
        viewModel.keptForScreen(DETAILS_ADAPTER_KEY) {
            val graph = context.appGraph
            val duplicates = viewModel.detailsDuplicateMarking(
                graph,
                StoredType.NOVELS,
                graph.novelPreferences.readerSkipDuplicateChapters(),
                viewModel.mergeActions,
                viewModel.snackbarHostState,
                context.applicationContext,
            )
            val aliases = graph.reikaiLibraryPreferences.tagAliasesFlow()
            NovelEntryAdapter(
                viewModel,
                coverViewModelFactory,
                duplicates,
                graph.volumePicking,
                aliases,
                graph.finishedChapters::of,
                graph.detailsPageTranslations,
            )
        }
    }
    val settings = remember(viewModel) { viewModel.detailsSettings(context.appGraph) }
    val neutralState by adapter.state.collectAsStateWithLifecycle()
    // Registered before the page loads, since the process can die behind the system picker and the answer then
    // reaches a rebuilt page that has not loaded yet.
    val exportEpub = rememberEpubExport(viewModel::exportEpub)

    // Decided by the neutral state alone, as on manga's page: it is mapped from the model's, so a loaded one means
    // the model's is Loaded too.
    val loaded = neutralState as? EntryDetailsScreenState.Loaded
    if (loaded == null) {
        EntryDetailsNotLoaded(neutralState, leave)
        return
    }
    val s = state as NovelDetailsState.Loaded
    TachiyomiTheme(
        seedColor = s.seedColor.takeIf {
            viewModel.themeCoverBased
        },
    ) {
        // The page WebView and Share open, so a merged novel offers the selected chip's.
        LaunchedEffect(s.webPage) { setAssistUrl(s.webPage?.url) }

        EntryDetailsContent(
            behavior = adapter,
            state = loaded,
            snackbarHostState = viewModel.snackbarHostState,
            isTabletUi = isTabletUi(),
            chapterSwipeStartAction = s.chapterSwipeActions.start,
            chapterSwipeEndAction = s.chapterSwipeActions.end,
            nav = EntryDetailsNavigation(
                navigateUp = leave,
                onOpenChapter = { chapterId ->
                    // Route to the chapter's own source (a unified-list row keeps its owning
                    // novelId). The All chip opens group scope; a source chip opens source scope.
                    // The model's state at the tap, so the lambda outlives an emission (as manga's).
                    val live = viewModel.state.value as? NovelDetailsState.Loaded
                    live?.let {
                        chapterToOpen(chapterId, it.chapters, it.resumeChapter, NovelChapter::id)
                    }?.let { ch ->
                        val sourceScoped = live.selectedSourceNovelId != null
                        context.startActivity(ReaderActivity.newNovelIntent(context, ch.novelId, ch.id, sourceScoped))
                    }
                },
                // Scoped to its source, so the reader does not swap the copy for another.
                onOpenCopy = { ownerId, chapterId ->
                    context.startActivity(ReaderActivity.newNovelIntent(context, ownerId, chapterId, true))
                },
                // Resume follows read aloud as Continue does; a tap on the same chapter is an open of it.
                onResume = { chapterId ->
                    val live = viewModel.state.value as? NovelDetailsState.Loaded
                    live?.let {
                        chapterToOpen(chapterId, it.chapters, it.resumeChapter, NovelChapter::id)
                    }?.let { ch ->
                        val sourceScoped = live.selectedSourceNovelId != null
                        context.startActivity(novelResumeIntent(context, ch.novelId, ch.id, sourceScoped))
                    }
                },
                // Not browsable for an uninstalled plugin, whose catalogue would open on nothing;
                // a genre then searches under the anchor's source.
                viewedSource = DetailsViewedSource(
                    SourceKey.Novel(s.browsableSourceId ?: s.novel.source),
                    browsable = s.browsableSourceId != null,
                ),
                onOpenFilterSettings = viewModel::showChapterSettingsDialog,
                onEditInterval = viewModel::showSetFetchIntervalDialog,
                onOpenPageSelector = viewModel::showPageSelectorDialog,
                // The scope a chapter tapped here opens in: the chip's source, else the group.
                onSearchText = {
                    navigator.push(
                        NovelChapterSearchRoute(
                            novelId = s.selectedSourceNovelId ?: s.novel.id,
                            sourceScoped = s.selectedSourceNovelId != null,
                        ),
                    )
                },
                onWordCount = viewModel::showWordCountDialog,
                onExport = viewModel::showExportDialog,
                chapterTranslation = translationSetup.chapters(
                    translateDownloaded = viewModel::translateDownloaded,
                    translateSelected = viewModel::translateSelected,
                    deleteSelected = viewModel::deleteSelectedTranslations,
                ),
                onOpenFolder = {
                    scope.launch { openDownloadFolder(context, viewModel.viewedDownloadDir()) }
                },
                onOpenSourceSettings = viewModel::showSourceSettings
                    .takeIf { s.sourceHasSettings },
            ),
            settings = settings,
            volumeMoves = remember(viewModel) { viewModel.detailsVolumeMoves(viewModel.snackbarHostState) },
        )

        EntryDetailsDialogHost(
            s.toSharedDetailsDialog(viewModel.isUpdateIntervalEnabled),
            adapter,
            viewModel::dismissDialog,
        )
        val translatedWord = stringResource(MR.strings.export_epub_text_translated)
        NovelDetailsDialogs(s, viewModel) { pictures, from, to, mode ->
            val run = viewModel.exportRun(from, to)
            // A range past what the dialog counted is never widened to every chapter.
            if (from >= 1 && run == null) return@NovelDetailsDialogs
            viewModel.askBeforeExport(pictures, run, mode) {
                exportEpub(pictures, run, mode, epubFileName(mode.bookTitle(s.novel.title, translatedWord)), null)
            }
        }
        val isCheckingExport by viewModel.isCheckingExport.collectAsStateWithLifecycle()
        if (isCheckingExport) NovelExportCheckDialog(onCancel = viewModel::cancelExportCheck)
        val exportAsk by viewModel.exportAsk.collectAsStateWithLifecycle()
        exportAsk?.let { ask ->
            ExportAskDialog(
                count = ask.count,
                billing = ask.billing,
                onConfirm = {
                    viewModel.confirmExportAsk()
                    val agreed = ask.billing.payees
                    if (ask.target == null) {
                        val name = epubFileName(ask.mode.bookTitle(s.novel.title, translatedWord))
                        exportEpub(ask.includePictures, ask.run, ask.mode, name, agreed)
                    } else {
                        viewModel.exportEpub(
                            ask.target,
                            ask.includePictures,
                            ask.run,
                            ask.mode,
                            agreed,
                            ask.pickedSince,
                        )
                    }
                },
                onDismissRequest = viewModel::dismissExportAsk,
            )
        }
        ChapterTranslationDialogs(viewModel.translationVerbs)
    }
}

/**
 * Opens the system picker for an EPUB and hands its answer to [export] with the choice made before it opened, and when.
 * The choice is saved, so an answer reaching a page rebuilt after the process died still names its chapters, and the
 * engines the ask before it named.
 */
@Composable
internal fun rememberEpubExport(
    export: (
        target: Uri,
        includePictures: Boolean,
        run: EpubRun?,
        mode: EpubTextMode,
        agreed: Payees?,
        pickedSince: Long,
    ) -> Unit,
): (includePictures: Boolean, run: EpubRun?, mode: EpubTextMode, fileName: String, agreed: Payees?) -> Unit {
    val context = LocalContext.current
    // Pictures, then the run's position and its end chapters' ids, a position of 0 exporting every chapter, then the
    // text mode and when the picker opened.
    var exportChoice by rememberSaveable { mutableStateOf(longArrayOf()) }
    var exportAgreed by rememberSaveable { mutableStateOf<String?>(null) }
    val saveEpub = remember { ActivityResultContracts.CreateDocument(LocalImport.EPUB_TYPE) }
    val epubSaver = rememberLauncherForActivityResult(saveEpub) { uri ->
        val choice = exportChoice
        if (uri != null && choice.size == 6) {
            val run = choice[1].takeIf { it > 0 }?.let { EpubRun(it.toInt(), choice[2], choice[3]) }
            val mode = EpubTextMode.entries[choice[4].toInt()]
            export(uri, choice[0] == 1L, run, mode, exportAgreed?.let(::Payees), choice[5])
        }
    }
    return { pictures, run, mode, fileName, agreed ->
        exportAgreed = agreed?.joined
        exportChoice = longArrayOf(
            if (pictures) 1L else 0L,
            run?.position?.toLong() ?: 0L,
            run?.firstId ?: 0L,
            run?.lastId ?: 0L,
            mode.ordinal.toLong(),
            System.currentTimeMillis(),
        )
        epubSaver.launchOrToast(context, fileName)
    }
}

/** The novel dialogs that stay per-type (their data genuinely diverges); the shared ones go through
 *  [EntryDetailsDialogHost]. */
@Composable
private fun NovelDetailsDialogs(
    state: NovelDetailsState.Loaded,
    viewModel: NovelDetailsViewModel,
    onExport: (includePictures: Boolean, from: Int, to: Int, mode: EpubTextMode) -> Unit,
) {
    val navigator = LocalNavigator.current
    when (val dialog = state.dialog) {
        is NovelDetailsDialog.ChangeCategory -> ChangeCategoryDialog(
            initialSelection = dialog.initialSelection,
            onDismissRequest = viewModel::dismissDialog,
            onEditCategories = { navigator.push(CategoryRoute) },
            onConfirm = { include, _ -> viewModel.applyCategories(include) },
        )
        is NovelDetailsDialog.DuplicateNovel -> EntryDuplicateDialog(
            prompt = dialog.prompt,
            card = NovelWithChapterCount::toDuplicateCard,
            onDismissRequest = viewModel::dismissDialog,
            onConfirm = viewModel::addFavoriteAnyway,
            onOpen = { navigator.push(EntryId.Novel(it.novel.id).detailsRoute()) },
            onMigrate = { viewModel.startMigrate(it.novel.id) },
            onAddToGroup = viewModel::addToExistingGroup,
        )
        NovelDetailsDialog.ChapterSettings -> NovelChapterSettingsDialog(
            sorting = state.sorting,
            sortDescending = state.sortDescending,
            filters = state.chapterFilters,
            scanlators = state.scanlators,
            onExcludeScanlators = viewModel::setExcludedScanlators,
            downloadedFilterLocked = state.downloadedFilterLocked,
            hideChapterTitles = state.hideChapterTitles,
            showChapterThumbnail = state.showChapterThumbnail,
            onDismiss = viewModel::dismissDialog,
            onSortModeChange = viewModel::setSortMode,
            onReadFilterChange = viewModel::setReadFilter,
            onBookmarkedFilterChange = viewModel::setBookmarkedFilter,
            onDownloadedFilterChange = viewModel::setDownloadedFilter,
            onDisplayChange = viewModel::setHideChapterTitles,
            onChapterThumbnailChange = viewModel::setChapterThumbnail,
            onSetAsDefault = viewModel::setChapterSettingsAsDefault,
            onReset = viewModel::resetChapterSettings,
        )
        is NovelDetailsDialog.SourceSettings -> when (val settings = dialog.source.settings) {
            is NovelSettings.LnSchema -> NovelSourceSettingsSheet(settings, onDismiss = viewModel::dismissDialog)
            // A screen of its own rather than a sheet, so the dialog only hands over to it.
            is NovelSettings.PreferenceScreen -> LaunchedEffect(dialog) {
                viewModel.dismissDialog()
                navigator.push(SourceKey.Novel(dialog.source.id).preferencesRoute())
            }
            null -> {}
        }
        is NovelDetailsDialog.WordCount -> {
            val checked by viewModel.wordCountChecked.collectAsStateWithLifecycle()
            NovelWordCountDialog(dialog, checked, onDismissRequest = viewModel::dismissDialog)
        }
        is NovelDetailsDialog.ExportEpub -> NovelExportDialog(
            dialog = dialog,
            onDownloadMissing = { viewModel.downloadMissingForExport(dialog.missing) },
            onExport = onExport,
            onDismissRequest = viewModel::dismissDialog,
        )
        NovelDetailsDialog.PageSelector -> NovelPageSelectorSheet(
            pages = state.pages,
            selectedIndex = state.pageIndex,
            onSelect = viewModel::selectPage,
            onDismiss = viewModel::dismissDialog,
        )
        is NovelDetailsDialog.Migrate -> EntryMigrateFor(
            contentType = ContentType.NOVELS,
            currentId = dialog.currentId,
            targetId = dialog.targetId,
            onDismissRequest = viewModel::dismissDialog,
        )
        else -> {}
    }
}

// Map a novel dialog to the shared union for the dialogs both content types render (EntryDetailsDialogHost);
// the per-type ones (change-category, duplicate, chapter-settings, source-settings, page-selector, word
// count, migrate)
// stay in NovelDetailsDialogs.
private fun NovelDetailsState.Loaded.toSharedDetailsDialog(isUpdateIntervalEnabled: Boolean): EntryDetailsDialog? =
    when (val d = dialog) {
        is NovelDetailsDialog.RelinkSeries -> EntryDetailsDialog.RelinkSeries(d.title, d.candidates)
        NovelDetailsDialog.SetFetchInterval -> EntryDetailsDialog.SetFetchInterval(
            interval = intervalNovel.fetchInterval,
            nextUpdate = intervalNovel.expectedNextUpdate(),
            editable = isUpdateIntervalEnabled,
        )
        // Seed from the ANCHOR, not displayNovel: save diffs each field against the anchor row, so
        // seeding from a selected merge sibling would persist its every differing field as an
        // override on an untouched Save. Matches the manga side (seed and diff share one entry).
        NovelDetailsDialog.EditInfo -> editInfoDialog(
            novel,
            customInfo,
            Novel::withCustomInfo,
            Novel::toEntryEditInfoUi,
            coverModel = { url -> novel.asNovelCover(url.ifBlank { null }) },
        )
        is NovelDetailsDialog.FullCover -> EntryDetailsDialog.Cover(d.volume)
        is NovelDetailsDialog.ManageSources -> EntryDetailsDialog.ManageSources(
            sources = d.sources,
            isOverridden = d.isOverridden,
        )
        is NovelDetailsDialog.DeleteChapters -> EntryDetailsDialog.DeleteChapters(d.chapters.map { it.id })
        is NovelDetailsDialog.ClearDownloads -> EntryDetailsDialog.ClearDownloads(d.target)
        is NovelDetailsDialog.RemoveFromLibrary -> EntryDetailsDialog.RemoveFromLibrary(
            d.removal,
            novel.withCustomInfo(customInfo).title,
        )
        is NovelDetailsDialog.ChapterNumber -> EntryDetailsDialog.ChapterNumber(d.edit)
        else -> null
    }

/** Seed the shared edit-info dialog from a novel's effective (edited) values. */
internal fun Novel.toEntryEditInfoUi(altTitles: List<String>) = EntryEditInfoUi(
    title = title,
    author = author.orEmpty(),
    artist = artist.orEmpty(),
    description = description.orEmpty(),
    genre = genre.orEmpty(),
    status = status,
    thumbnailUrl = thumbnailUrl.orEmpty(),
    altTitles = altTitles,
)
