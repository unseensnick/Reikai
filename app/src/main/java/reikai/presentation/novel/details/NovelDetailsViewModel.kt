package reikai.presentation.novel.details

import android.content.Context
import android.net.Uri
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.presentation.manga.DownloadAction
import eu.kanade.presentation.manga.components.ChapterDownloadAction
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.model.TrackMangaMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import mihon.core.metro.AppCoroutineScope
import reikai.data.coil.extractCoverColor
import reikai.data.coil.seedColor
import reikai.data.local.CombineLocalVolumes
import reikai.data.local.LocalSeriesRelink
import reikai.data.novel.NovelChapterSyncRules
import reikai.data.novel.NovelStatusCode
import reikai.data.novel.StoredDetails
import reikai.data.novel.refreshNovelFromSource
import reikai.data.novel.storeRefreshedNovel
import reikai.data.novel.syncChaptersWithNovelSource
import reikai.data.novel.syncOpenedChapters
import reikai.data.novel.toNovel
import reikai.data.novel.updateNovelFetchInterval
import reikai.data.novel.withDetails
import reikai.data.updateerror.refreshFailureMessage
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.ChapterNumberEdit
import reikai.domain.chapter.ChapterNumberHint
import reikai.domain.chapter.ChapterNumberOverrideRepository
import reikai.domain.chapter.DownloadCandidates
import reikai.domain.chapter.EditChapterNumber
import reikai.domain.chapter.LocalChapterTombstones
import reikai.domain.chapter.ReadingOrder
import reikai.domain.chapter.chapterGroups
import reikai.domain.chapter.groupsExcluded
import reikai.domain.chapter.hiding
import reikai.domain.download.SourceContacts
import reikai.domain.download.downloadStateOf
import reikai.domain.download.rowDownloadChapters
import reikai.domain.download.runChapterAction
import reikai.domain.download.swipeDownloadAction
import reikai.domain.entry.EntryId
import reikai.domain.entry.ResetEntryInfo
import reikai.domain.library.ChapterSwipeActions
import reikai.domain.library.StoredType
import reikai.domain.library.chapterSwipeActions
import reikai.domain.merge.ChapterGap
import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.DetailsRemoval
import reikai.domain.merge.DownloadTargets
import reikai.domain.merge.GroupChapterFlags
import reikai.domain.merge.GroupMarks
import reikai.domain.merge.MergeScope
import reikai.domain.merge.NewChapterDownloads
import reikai.domain.merge.RemovalPrompt
import reikai.domain.merge.mergeMemberName
import reikai.domain.merge.refreshMergeGroup
import reikai.domain.novel.NovelChapterListEntry
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelChapterSettings
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.NovelMergedChapterProvider
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.buildNovelChapterListEntries
import reikai.domain.novel.downloadedChapterIds
import reikai.domain.novel.gapPresent
import reikai.domain.novel.hiddenKey
import reikai.domain.novel.hiddenRows
import reikai.domain.novel.interactor.FilterNovelChaptersForDownload
import reikai.domain.novel.interactor.GetCustomNovelInfo
import reikai.domain.novel.interactor.GetNovelTracks
import reikai.domain.novel.interactor.RefreshNovelTracks
import reikai.domain.novel.interactor.RemoveNovelsFromLibrary
import reikai.domain.novel.interactor.SetCustomNovelInfo
import reikai.domain.novel.interactor.SetNovelChapterFlags
import reikai.domain.novel.interactor.SetNovelReadStatus
import reikai.domain.novel.model.CustomNovelInfo
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelChapterFlags
import reikai.domain.novel.model.NovelCover
import reikai.domain.novel.model.NovelWithChapterCount
import reikai.domain.novel.model.asNovelCover
import reikai.domain.novel.model.effectiveBookmarkedFilter
import reikai.domain.novel.model.effectiveDownloadedFilter
import reikai.domain.novel.model.effectiveHideChapterTitles
import reikai.domain.novel.model.effectiveReadFilter
import reikai.domain.novel.model.effectiveShowChapterThumbnail
import reikai.domain.novel.model.effectiveSortDescending
import reikai.domain.novel.model.effectiveSorting
import reikai.domain.novel.model.readingOrderComparator
import reikai.domain.novel.novelMissingChapterCount
import reikai.domain.novel.ownersOf
import reikai.domain.novel.text.NovelWords
import reikai.domain.novel.track.TrackNovelChapter
import reikai.domain.novel.track.toUiTrack
import reikai.domain.reader.ChapterListFilters
import reikai.domain.reader.novelChapterListFilters
import reikai.domain.source.SourceKey
import reikai.domain.track.EntryTrackPorts
import reikai.domain.track.TrackedChapterNumber
import reikai.domain.track.autobind.AutoBindTrackers
import reikai.domain.track.autobind.TrackingButtonState
import reikai.domain.track.autobind.offerTrackers
import reikai.domain.track.autobind.trackingButtonState
import reikai.novel.content.NovelWordDensity
import reikai.novel.download.NovelDownload
import reikai.novel.download.NovelDownloadCache
import reikai.novel.download.NovelDownloadManager
import reikai.novel.download.NovelDownloadedTexts
import reikai.novel.download.toDownloadState
import reikai.novel.export.EpubRun
import reikai.novel.export.EpubTextMode
import reikai.novel.export.ExportedChapters
import reikai.novel.export.NovelEpubExportWorker
import reikai.novel.export.chaptersInRun
import reikai.novel.install.LnPluginInstaller
import reikai.novel.install.RunSources
import reikai.novel.install.unreachable
import reikai.novel.local.LocalNovelSource
import reikai.novel.source.NovelSource
import reikai.novel.source.NovelSourceManager
import reikai.presentation.browse.AddFavoriteResult
import reikai.presentation.browse.DuplicatePrompt
import reikai.presentation.details.AddToLibraryOffer
import reikai.presentation.details.ClearDownloadsTarget
import reikai.presentation.details.EntryAutoTrackOnMarkRead
import reikai.presentation.details.EntryChapterListItem
import reikai.presentation.details.EntryEditInfoUi
import reikai.presentation.details.EntryManageSourceInfo
import reikai.presentation.details.EntryMergeActionHost
import reikai.presentation.details.EntryMergeGroupHost
import reikai.presentation.details.EntryMergeSource
import reikai.presentation.details.EntrySourceState
import reikai.presentation.details.EntryWebPage
import reikai.presentation.details.ScanlatorFilterState
import reikai.presentation.details.ScanlatorFilterView
import reikai.presentation.details.ShownWebPage
import reikai.presentation.details.buildTrackerAutofillCandidates
import reikai.presentation.details.downloadFolderOwner
import reikai.presentation.details.groupSourceTags
import reikai.presentation.details.headerNamesWholeGroup
import reikai.presentation.details.hiddenChapterIdsIn
import reikai.presentation.details.loadThenRenderOn
import reikai.presentation.details.observeScanlatorFilter
import reikai.presentation.details.offerToDeleteDownloads
import reikai.presentation.details.overridesOver
import reikai.presentation.details.saveScanlatorFilter
import reikai.presentation.details.unifiedViewMember
import reikai.presentation.details.webPageOf
import reikai.presentation.library.sourceKeyQuery
import reikai.presentation.novel.browse.NovelLibraryAdder
import reikai.presentation.novel.selectChaptersForDownloadAction
import reikai.presentation.selection.EntrySelection
import reikai.presentation.selection.SelectionState
import reikai.presentation.translate.ChapterTranslationVerbs
import reikai.storage.deleteUnwritten
import reikai.translate.Billing
import reikai.translate.NovelChapterTranslation
import reikai.translate.Payees
import reikai.translate.TranslationActions
import reikai.translate.TranslationPlanning
import reikai.translate.toPicked
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.util.lang.SubscriberGate
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchUI
import tachiyomi.core.common.util.lang.pausedWhileUnsubscribed
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.model.NoChaptersException
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.track.model.Track
import tachiyomi.i18n.MR
import kotlin.time.Duration.Companion.seconds

/**
 * Light-novel details state holder, re-typed from Yōkai's `NovelDetailsViewModel` onto the Mihon
 * repos. DB-first: the stored novel + its chapters drive the screen; the source is hit only on first
 * open (no local chapters) or an explicit [refresh]. Owns favorite, categories, edit-info, chapter
 * sort/filter/display, multi-select read/bookmark, and the cover-tint seed. A merged series is
 * surfaced through the [NovelDetailsState.Loaded.displayNovel] seam.
 */
@AssistedInject
class NovelDetailsViewModel(
    @AppCoroutineScope private val appScope: CoroutineScope,
    @Assisted private val novelId: Long,
    @Assisted val isFromSource: Boolean,
    private val novelRepo: NovelRepository,
    private val coverCache: CoverCache,
    private val resetEntryInfo: ResetEntryInfo,
    private val setNovelChapterFlags: SetNovelChapterFlags,
    private val chapterSettings: NovelChapterSettings,
    private val chapterRepo: NovelChapterRepository,
    private val downloadManagerProvider: () -> NovelDownloadManager,
    private val novelDownloadCache: NovelDownloadCache,
    private val sourceManager: NovelSourceManager,
    private val installer: LnPluginInstaller,
    private val filterChaptersForDownload: FilterNovelChaptersForDownload,
    private val novelLibraryAdder: NovelLibraryAdder,
    private val setNovelReadStatus: SetNovelReadStatus,
    private val novelPreferences: NovelPreferences,
    private val uiPreferences: UiPreferences,
    private val mergeManager: NovelMergeManager,
    private val mergedChapterProvider: NovelMergedChapterProvider,
    private val newChapterDownloads: NewChapterDownloads,
    private val libraryPreferences: LibraryPreferences,
    private val syncRules: NovelChapterSyncRules,
    private val localSeriesRelink: LocalSeriesRelink,
    private val editChapterNumber: EditChapterNumber,
    private val context: Context,
    // Non-destructive custom-info overlay (edits never touch the novels row, so Reset is clean).
    private val getCustomNovelInfo: GetCustomNovelInfo,
    private val setCustomNovelInfo: SetCustomNovelInfo,
    private val getNovelTracks: GetNovelTracks,
    private val refreshNovelTracks: RefreshNovelTracks,
    private val trackNovelChapter: TrackNovelChapter,
    private val trackedChapterNumber: TrackedChapterNumber,
    private val trackerManager: TrackerManager,
    private val trackPreferences: TrackPreferences,
    private val basePreferences: BasePreferences,
    private val removeNovelsFromLibrary: RemoveNovelsFromLibrary,
    private val combineLocalVolumes: CombineLocalVolumes,
    private val trackPorts: EntryTrackPorts,
    private val autoBindTrackers: AutoBindTrackers,
    private val downloadedTexts: NovelDownloadedTexts,
    private val sourceContacts: SourceContacts,
    private val translation: NovelChapterTranslation,
    private val translationActions: TranslationActions,
    private val exportedChapters: ExportedChapters,
) : ViewModel() {

    private val subscriberGate = SubscriberGate()

    // Building the manager restores the persisted queue and can start the download worker, so it is
    // resolved on first read rather than at construction: every read sits inside a coroutine, which
    // keeps that work off the thread the screen opens on and skips it when nothing reads it at all.
    private val downloadManager: NovelDownloadManager get() = downloadManagerProvider()

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(novelId: Long, isFromSource: Boolean): NovelDetailsViewModel
    }

    /** Hosts the merge split/remove Undo snackbars; wired into the details Scaffold. */
    val snackbarHostState = SnackbarHostState()
    private val addToLibraryOffer = AddToLibraryOffer(snackbarHostState, context)

    // Every holder sits above the state and the init block: the state captures them, and init starts work
    // writing them, while the constructor is still running, and a holder declared below would be null then.

    /** The opened novel's plugin as the plugin host answered for it; source-dependent ops defer until set. */
    private val anchorSource = MutableStateFlow<SourceLookup>(SourceLookup.Pending)

    private val resolvedSource: NovelSource? get() = (anchorSource.value as? SourceLookup.Resolved)?.source

    /** Whether the opened id has no row, which shows a not-found page while nothing else can show. */
    private val notFound = MutableStateFlow(false)

    // Set off the main thread by the first fetch, read on it by a pull to refresh.
    @Volatile
    private var refreshJob: Job? = null
    private var seededCover: NovelCover? = null

    /** The opened novel's id (the merge "current" source); set once the anchor resolves. */
    @Volatile
    private var anchorNovelId = -1L

    /** The page (index into [NovelDetailsState.Loaded.pages]) the chapter list is showing. */
    private val pageIndex = MutableStateFlow(0)

    /** novelId -> resolved source for every grouped sibling (unified rank, chips, reader routing). Novel-only
     *  (manga has no analogue), so it stays here and is populated inside the host's source resolver. */
    private val siblingSources = MutableStateFlow<Map<Long, NovelSource>>(emptyMap())

    /** Every grouped member as stored, by id, installed plugin or not: a chapter's owner for the hidden rule. */
    @Volatile
    private var members: Map<Long, Novel> = emptyMap()

    /** The grouped members whose source is installed, loaded or not: the queue translates a row from its own copy there. */
    @Volatile
    private var heldMembers: Set<Long> = emptySet()

    // The chapter multi-select. The state shows it retained to the visible rows; the verbs retain it before
    // they write, so a range anchor the list dropped stays dropped.
    private val chapterSelection = MutableStateFlow(SelectionState<Long>())

    /** The opened novel as stored, which owns the chapters no other member does. */
    @Volatile
    private var anchor: Novel? = null

    private val storedAnchor: Flow<Novel?> =
        novelRepo.getByIdAsFlow(novelId).onEach { stored -> stored?.let { anchor = it } }

    /**
     * Shared merge read/observe wiring: the group ids, the selected source chip, the membership observer,
     * and the switcher chips. Written once in [EntryMergeGroupHost] (the manga model composes the same host),
     * so the read wiring can't drift between content types the way it did before. The two per-type seams:
     * [EntryMergeGroupHost.observe]'s anchor flow resolves the novel's anchor from url + source (and updates
     * [anchorNovelId]) before recomputing the group, and the source resolver does the async plugin-load,
     * builds [siblingSources], and returns the chips.
     */
    private val mergeGroup = EntryMergeGroupHost(
        mergeManager = mergeManager,
        initialIds = longArrayOf(),
        anchorChanges = storedAnchor
            .filterNotNull()
            .onEach { anchorNovelId = it.id }
            .map { it.id },
        onSourceChange = { from, to ->
            chapterSelection.update { EntrySelection.afterChipFlip(it, from, to) }
            pageIndex.value = 0
        },
        resolveSources = { ids -> resolveMergeSources(ids) },
    )

    /** User-hidden chapters, keyed `"<source>|<chapterUrl>"` (restore-stable). Filtered out of the
     *  list unless [showHiddenFlow] is on (then shown dimmed). */
    private val hiddenChaptersPref = novelPreferences.hiddenChapters()
    private val numberHintMemo = ChapterNumberHint.Memo<NovelChapter>()

    /** Whether hidden chapters are temporarily shown (dimmed) so they can be unhidden. */
    private val showHiddenFlow = MutableStateFlow(false)

    /** Paged keys already lazily fetched, so an empty page doesn't re-fetch on every flow emission. */
    private val triedPages = java.util.Collections.synchronizedSet(HashSet<String>())

    /** Tried pages whose fetch failed, tried again once the user picks the page again. */
    private val failedPages = java.util.Collections.synchronizedSet(HashSet<String>())

    private val dialog = MutableStateFlow<NovelDetailsDialog?>(null)

    private val isRefreshing = MutableStateFlow(false)

    // A count, since a fetch for a page the user moved off runs on beside the next one.
    private val pagesLoading = MutableStateFlow(0)

    // The stored rows are read again as each fetch ends, so the page shows as loading until its list holds what was
    // fetched, as manga's does: the database flow alone would bring the rows some time after the flag fell.
    private val reads = MutableStateFlow(0)

    /** Cover-derived tint, extracted once; see [updateSeedColor]. */
    private val seedColor = MutableStateFlow<Color?>(null)

    private val anchorIdChanges = storedAnchor.map { it?.id }.distinctUntilChanged()

    // DB-first: the stored anchor novel + the resolved merge group drive the chapter list. The unified
    // ("All") view pools every grouped source's chapters into one list (no page bar); a selected source
    // chip (or a non-merged novel) keeps its own per-page lazy list. Null while the novel has no stored row.
    private val chapterList: Flow<NovelDetailsState.Loaded?> = combine(
        reads.flatMapLatest { read -> storedAnchor.map { it to read } },
        mergeGroup.state,
        pageIndex,
        // In the combine only to rebuild with the chips once they resolve.
        mergeGroup.chips,
    ) { (anchor, read), group, idx, _ -> ChapterInputs(anchor, group, idx, read) }
        // A hide, the show-hidden toggle or a download only renders the loaded rows again, as manga's list does.
        .loadThenRenderOn(
            merge(hiddenChaptersPref.changes(), showHiddenFlow, novelDownloadCache.changes.pausedWhileUnsubscribed()),
        ) { (stored, group, idx, read) ->
            shownSettings(stored, group.ids.firstOrNull()).flatMapLatest { anchor ->
                when {
                    anchor == null -> flowOf(null)
                    group.ids.size > 1 && group.selected == null -> unifiedChapters(anchor, group)
                    else -> singleChapters(anchor, group, idx)
                }
            }.map { render -> read to render }
        }
        // The loads read the database on the collector's thread; the render's sort and filter are CPU work.
        .flowOn(Dispatchers.IO)
        .mapLatest { (read, render) -> render?.invoke()?.copy(read = read) }
        .onEach { it?.let { list -> updateSeedColor(list.displayNovel) } }
        .flowOn(Dispatchers.Default)

    /**
     * Sort, filter and display are the group's shared settings, its settings owner's (GroupChapterSettings).
     * Opened through another member, the owner's row is watched, as manga watches every member's: a pick here
     * writes the opened row first and the owner's after it, so a read made on the first write can miss it.
     */
    private fun shownSettings(stored: Novel?, ownerId: Long?): Flow<Novel?> = when {
        stored == null || ownerId == null || ownerId == stored.id -> flowOf(stored)
        else -> novelRepo.getByIdAsFlow(ownerId).map { chapterSettings.shownWith(stored, it) }.distinctUntilChanged()
    }

    /** The viewed member's page, keyed by (novel id, url, source). Never awaited by the list: a plugin
     *  answers every call behind one lock, so another call holding it would hold the whole page back. */
    private val webPages = ShownWebPage<Triple<Long, String, NovelSource>>(viewModelScope) { (id, url, source) ->
        source.webPageOf(id, url)
    }

    // Every member's own row under All, watched so a sibling's new tags or title reach the page with no
    // chapter change. Kept out of unifiedChapters, whose rebuild re-reads the stitch.
    private val groupMembers: Flow<List<Novel>> = mergeGroup.state
        .map { group -> if (group.ids.size > 1 && group.selected == null) group.ids.toList() else emptyList() }
        .distinctUntilChanged()
        .flatMapLatest { ids ->
            if (ids.isEmpty()) {
                flowOf(emptyList())
            } else {
                combine(ids.map(novelRepo::getByIdAsFlow)) { rows -> rows.filterNotNull() }
            }
        }

    // Kept apart from the rows, so a plugin lookup, a page address or a member's row landing after the page
    // shows marks it without a rebuild.
    private val sourcedChapterList = combine(chapterList, anchorSource, webPages.pages, groupMembers) {
            list,
            lookup,
            _,
            members,
        ->
        list?.withSource(lookup)?.withMembers(members)
    }

    /** Under All, the group's members as [groupMembers] reads them, and whose folder Open folder opens. */
    private fun NovelDetailsState.Loaded.withMembers(members: List<Novel>): NovelDetailsState.Loaded =
        if (members.isEmpty()) {
            this
        } else {
            copy(groupNovels = members, downloadFolderOwner = downloadFolderOwnerOf(null, members, novel))
        }

    /** The live queue's states. Only the active ones (queued/downloading/error) live here; a finished download
     *  is read from [NovelDetailsState.Loaded.downloadedChapterIds] (disk-derived) instead. */
    private val downloadStates = flow { emitAll(downloadManager.queueState) }
        .pausedWhileUnsubscribed()
        .map { queue -> queue.associate { it.chapterId to it.state.toDownloadState() } }

    /** The action-row Tracking button, counted by the tracking sheet's own offer rule, the one the manga
     *  details screen runs too. */
    private val trackingButton = anchorIdChanges
        .flatMapLatest { novelId ->
            if (novelId == null) {
                flowOf(TrackingButtonState(count = 0, hasTrackers = false))
            } else {
                // The port's read spans the merge group, so a track bound on a sibling source counts.
                val port = trackPorts.of(EntryId.Novel(novelId))
                combine(port.tracks(), trackerManager.loggedInTrackersFlow()) { tracks, loggedIn ->
                    val offered = offerTrackers(port, loggedIn, autoBindTrackers).offered
                    trackingButtonState(tracks.map { it.trackerId }, offered)
                }
            }
        }
        .distinctUntilChanged()
        .onStart { emit(TrackingButtonState(count = 0, hasTrackers = false)) }

    /** The novel's custom-info overlay, so the header, description, tags, and cover show the user's edits (the
     *  raw novel stays source-accurate). A write to custom_novel_info re-emits and the display follows. */
    private val customInfo = anchorIdChanges
        .flatMapLatest { novelId -> if (novelId == null) flowOf(null) else getCustomNovelInfo.subscribe(novelId) }

    /** The selected source chip's own overlay, read for its cover alone (`shownNovel`). */
    private val chipCustomInfo = mergeGroup.selectedSourceChanges
        .flatMapLatest { id -> id?.let(getCustomNovelInfo::subscribe) ?: flowOf(null) }

    val state: StateFlow<NovelDetailsState> = combine(
        sourcedChapterList,
        combine(downloadStates, trackingButton, combine(customInfo, chipCustomInfo, ::Pair), ::Triple),
        combine(chapterSelection, dialog, isRefreshing, pagesLoading.map { it > 0 }, seedColor, ::Overlay),
        notFound,
    ) { list, (downloads, tracking, info), overlay, notFound ->
        val isBehind = list != null && list.read < reads.value
        list?.copy(
            downloadStates = downloads,
            trackingCount = tracking.count,
            hasLoggedInTrackers = tracking.hasTrackers,
            customInfo = info.first,
            chipCustomInfo = info.second,
            dialog = overlay.dialog,
            selection = EntrySelection.retain(overlay.selection, list.chapters.map { it.id }).selection,
            // A paged novel's rows load under its own page's spinner
            isRefreshing = overlay.isRefreshing || (isBehind && list.pages.isEmpty()),
            isPageLoading = overlay.isPageLoading || isBehind,
            seedColor = overlay.seedColor,
        )
            ?: NovelDetailsState.NotFound.takeIf { notFound }
            ?: NovelDetailsState.Loading
    }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope + subscriberGate, subscriberGate.whileSubscribed(5.seconds), NovelDetailsState.Loading)

    init {
        // Eager, unlike the state: the merge verbs read the group synchronously.
        mergeGroup.observe(viewModelScope)
        viewModelScope.launchIO {
            val opened = novelRepo.getById(novelId)
            if (opened == null) notFound.value = true else resolveSource(opened)
        }
    }

    /**
     * Looks the opened novel's plugin up, then makes the first fetch when it has no chapters stored (a listing
     * opened from browsing). Decided from the stored rows, not the shown ones, so a filter hiding every chapter
     * does not fetch again, and before the plugin loads, as manga's seed decides it, so the spinner shows from
     * the first frame. The fetch is the refresh job, so a pull to refresh does not run a second one beside it.
     */
    private suspend fun resolveSource(opened: Novel) {
        val fetches = chapterRepo.getByNovelId(opened.id).isEmpty()
        if (fetches) {
            refreshJob = currentCoroutineContext().job
            isRefreshing.value = true
        }
        try {
            val _ = runCatchingCancellable { installer.ensureLoaded() }
            val lookup = sourceManager.get(opened.source)?.let(SourceLookup::Resolved) ?: SourceLookup.Missing
            anchorSource.value = lookup
            if (fetches && lookup is SourceLookup.Resolved) firstFetch(lookup.source)
        } finally {
            if (fetches) {
                // Let go before the spinner stops, so a pull made once it has stopped is never refused as this one
                refreshJob = null
                reads.update { it + 1 }
                isRefreshing.value = false
            }
        }
    }

    /**
     * Fetches the novel's details and chapters once. A failure goes in a snackbar under the stored row, as
     * manga's first fetch does, and a pull to refresh retries.
     */
    private suspend fun firstFetch(source: NovelSource) {
        val stored = novelRepo.getById(novelId) ?: return
        runCatchingCancellable { fetchAndSync(source, stored) }
            .onFailure { e ->
                val message = with(context) { e.refreshFailureMessage() }
                // Launched, not awaited: the snackbar waits for a dismissal, and the spinner with it.
                viewModelScope.launchUI { snackbarHostState.showSnackbar(message) }
            }
    }

    /**
     * The viewed member's source fields: a sibling's own source, the anchor's once its lookup answered. The
     * All view downloads and opens its page through [servedNovelOf] instead, while the anchor's plugin is gone.
     */
    private suspend fun NovelDetailsState.Loaded.withSource(lookup: SourceLookup): NovelDetailsState.Loaded {
        val anchorPlugin = (lookup as? SourceLookup.Resolved)?.source
        val siblings = siblingSources.value
        val viewSource = viewedNovelSource(displayNovel.id, novel.id, siblings, anchorPlugin)
        val served = servedNovelOf(siblings, anchorPlugin)
        val serving = served ?: displayNovel
        val servingSource = served?.let { siblings[it.id] } ?: viewSource
        return copy(
            sourceName = viewSource?.name ?: sourceManager.nameOf(displayNovel.source),
            webPage = servingSource?.let { webPages.of(Triple(serving.id, serving.url, it)) },
            sourceHasSettings = viewSource?.settings != null,
            // A local series is its own files, as manga's: nothing to browse to and nothing to download.
            browsableSourceId = viewSource?.id?.takeUnless(LocalNovelSource::isLocal),
            sourceState = if (LocalNovelSource.isLocal(serving.source)) {
                EntrySourceState.Local
            } else {
                novelSourceState(servingSource, serving.id == novel.id, lookup == SourceLookup.Missing)
            },
            servedNovel = served,
        )
    }

    /** The All view's [unifiedViewMember] when it is not the anchor, in the chips' order, which is the group's. */
    private suspend fun NovelDetailsState.Loaded.servedNovelOf(
        siblings: Map<Long, NovelSource>,
        anchorPlugin: NovelSource?,
    ): Novel? {
        if (!headerNamesWholeGroup(mergeSources.size, selectedSourceNovelId)) return null
        val servedId = unifiedViewMember(novel.id, mergeSources.map { it.id }) { id ->
            id in siblings || (id == novel.id && anchorPlugin != null)
        }
        return if (servedId == novel.id) null else novelRepo.getById(servedId)
    }

    private data class ChapterInputs(
        val anchor: Novel?,
        val group: EntryMergeGroupHost.GroupState,
        val pageIndex: Int,
        val read: Int,
    )

    private data class SingleInputs(
        val chapters: List<NovelChapter>,
        val gapRows: List<NovelChapter>,
        val siblings: List<NovelChapter>,
        val shown: Novel,
        val filter: ScanlatorFilterState,
    )

    /** What the page lays over the chapter list: written by the verbs, never derived from the rows. */
    private data class Overlay(
        val selection: SelectionState<Long>,
        val dialog: NovelDetailsDialog?,
        val isRefreshing: Boolean,
        val isPageLoading: Boolean,
        val seedColor: Color?,
    )

    /** The anchor's plugin as the host answered: not asked yet, not installed, or loaded. */
    private sealed interface SourceLookup {
        data object Pending : SourceLookup
        data object Missing : SourceLookup
        data class Resolved(val source: NovelSource) : SourceLookup
    }

    /**
     * Resolve each grouped source + build the switcher chips (the host's per-type source resolver). Async:
     * the plugin host must be loaded before a source resolves. Also populates [siblingSources] (the map the
     * unified ranking + reader routing read), which has no manga analogue, before returning the chips, so the
     * chips-change that re-emits the chapter combine already sees the up-to-date map. Empty (and clears the
     * sibling map) when not merged.
     */
    private suspend fun resolveMergeSources(ids: LongArray): List<EntryMergeSource> {
        if (ids.size <= 1) {
            members = emptyMap()
            heldMembers = emptySet()
            siblingSources.value = emptyMap()
            return emptyList()
        }
        val stored = ids.toList().mapNotNull { novelRepo.getById(it) }
        members = stored.associateBy { it.id }
        val _ = runCatchingCancellable { installer.ensureLoaded() }
        val resolved = HashMap<Long, NovelSource>()
        val chips = mutableListOf<EntryMergeSource>()
        for (novel in stored) {
            val id = novel.id
            val src = sourceManager.get(novel.source)
            if (src != null) resolved[id] = src
            val sourceName = sourceManager.nameOf(novel.source)
            chips +=
                EntryMergeSource(id, mergeMemberName(sourceName, novel.title, LocalNovelSource.isLocal(novel.source)))
        }
        heldMembers = members.filterValues { sourceManager.hasInstalled(it.source) }.keys
        siblingSources.value = resolved
        return chips
    }

    private fun scanlators(group: EntryMergeGroupHost.GroupState) = observeScanlatorFilter(
        group.viewedIds(novelId),
        chapterRepo::getAvailableScanlatorsAsFlow,
        chapterRepo::getExcludedScanlatorsAsFlow,
    ).distinctUntilChanged()

    // Retain the raw lists for gap detection and the lazy page fetch, even when every group is excluded.
    private fun List<NovelChapter>.visibleTo(filter: ScanlatorFilterState): List<NovelChapter> {
        if (filter.excludedById.values.all { it.isEmpty() }) return this
        return filterNot { chapter ->
            val excluded = filter.excludedById[chapter.novelId].orEmpty()
            val groups = chapterGroups(chapter.scanlators, chapter.scanlator)
            excluded.isNotEmpty() && groupsExcluded(groups, chapter.match.language, excluded)
        }
    }

    /** Unified ("All") view: pool every grouped source's chapters into one aggregated, reading-ordered
     *  list (no pagination, pages don't align across sources). Each chapter keeps its own novelId. */
    private fun unifiedChapters(anchor: Novel, group: EntryMergeGroupHost.GroupState): Flow<RenderRows> {
        val rows = combine(group.ids.map { chapterRepo.getByNovelIdAsFlow(it) }) { it.toList().flatten() }
        return combine(rows, scanlators(group), ::Pair).mapLatest { (stored, filter) ->
            val stitch = mergedChapterProvider.stitchOf(anchor.id)
            val pooled = stored.visibleTo(filter)
            suspend {
                unifiedLoaded(anchor, group, pooled, stitch, stored.gapPresent())
                    .copy(scanlators = filter.view, duplicateEvidence = stored)
            }
        }
    }

    private suspend fun unifiedLoaded(
        anchor: Novel,
        group: EntryMergeGroupHost.GroupState,
        pooled: List<NovelChapter>,
        stitch: List<ChapterUnit>,
        present: ChapterGap.Present,
    ): NovelDetailsState.Loaded {
        val ordered = mergedChapterProvider.merged(pooled, stitch)
        val flags = group.novelRowFlags(pooled, ordered, stitch)
        val isHidden = hiddenAmong(group.mergeScope, pooled, stitch)
        // The chips resolve the plugins before this list is rebuilt for them, so the map is current here.
        val installed = siblingSources.value
        fun fetched(isInstalled: (Long) -> Boolean) =
            DownloadTargets.of(group.mergeScope, pooled, ordered, stitch, { it.id }) { isInstalled(it.novelId) }
        return buildLoaded(
            group,
            anchor,
            anchor,
            ordered,
            emptyList(),
            0,
            flags.downloadedIds,
            // Filled in with the members (withMembers), which are watched apart from the chapters.
            null,
            flags.marks,
            // Off each source's own list: [ordered] is restamped and keeps one copy per chapter.
            pooled.numberHints(isHidden),
            // Off every source's too: a copy joined to another's row is no missing number.
            present,
            isHidden,
        ).copy(
            downloadTargets = fetched { it in installed },
            copiesElsewhere = flags.copiesElsewhere(fetched { it in heldMembers }),
        )
    }

    /** Which of [chapters] are on disk, each under its own novel: a unified merged list spans several. */
    private suspend fun downloadedIdsFor(chapters: List<NovelChapter>): Set<Long> =
        novelDownloadCache.downloadedChapterIds(chapters, novelRepo.ownersOf(chapters))

    /** Disk state is probed over every copy in [pooled], so a merged chapter reads as downloaded when any
     *  of the group's copies holds the file, not only the copy [shown] lists. */
    private suspend fun EntryMergeGroupHost.GroupState.novelRowFlags(
        pooled: List<NovelChapter>,
        shown: List<NovelChapter>,
        stitch: List<ChapterUnit>,
    ): GroupChapterFlags<NovelChapter> {
        val downloaded = withIOContext { downloadedIdsFor(pooled) }
        return rowFlags(pooled, shown, stitch, { it.id }, { it.read }, { it.bookmark }) { downloaded }
    }

    /** Single-source view: the anchor (non-merged or its own chip) or a selected sibling, with that
     *  novel's own per-page lazy list. A page is fetched only for the anchor (its source is resolved);
     *  a selected sibling shows what's stored until a refresh-all fills it. */
    private suspend fun singleChapters(
        anchor: Novel,
        group: EntryMergeGroupHost.GroupState,
        idx: Int,
    ): Flow<RenderRows> {
        val selected = group.selected
        val isAnchorView = selected == null || selected == anchor.id
        val viewNovel = if (isAnchorView) anchor else (novelRepo.getById(selected!!) ?: anchor)
        val pages = computePages(viewNovel)
        if (pages.isNotEmpty() && idx >= pages.size) {
            // Written where the page count is known; the reset re-runs the list on the first page.
            pageIndex.value = 0
            return emptyFlow()
        }
        val pageKey = pages.getOrNull(idx)
        val allChapters = chapterRepo.getByNovelIdAsFlow(viewNovel.id)
        val chapterFlow = if (pageKey ==
            null
        ) {
            allChapters
        } else {
            chapterRepo.getByNovelIdAndPageAsFlow(viewNovel.id, pageKey)
        }
        // A page's gaps are counted against every page stored, as the reader counts them; an unpaged
        // list already holds them all, and its query is not opened twice.
        val otherPages = if (pageKey == null) flowOf(null) else allChapters
        // The siblings' rows are not shown here, but a chapter read on one of them still reads as read
        // on this chip, so they are watched too rather than read once: reading elsewhere has to reach
        // this list the same way it reaches the unified one.
        val siblingFlows = group.ids
            .filter { it != viewNovel.id }
            .map { chapterRepo.getByNovelIdAsFlow(it, applyScanlatorFilter = true) }
        val siblingChapters = if (siblingFlows.isEmpty()) {
            flowOf(emptyList())
        } else {
            combine(siblingFlows) { rows -> rows.toList().flatten() }
        }
        // A sibling chip's row is watched like manga's, so its notes or a refresh reach the page; the
        // anchor's already arrives live through storedAnchor.
        val viewRow = if (isAnchorView) flowOf(viewNovel) else novelRepo.getByIdAsFlow(viewNovel.id).filterNotNull()
        // Fold the plugin's answer in so a page shown before it loaded is still fetched once it has.
        return combine(
            chapterFlow,
            otherPages,
            combine(siblingChapters, viewRow, ::Pair),
            anchorSource,
            scanlators(group),
        ) { chapters, allPages, (siblings, shown), _, filter ->
            SingleInputs(chapters, allPages ?: chapters, siblings, shown, filter)
        }
            .mapLatest { (stored, gapRows, siblings, shown, filter) ->
                val chapters = stored.visibleTo(filter)
                val stitch = mergedChapterProvider.stitchOf(viewNovel.id)
                suspend {
                    val flags = group.novelRowFlags(chapters + siblings, chapters, stitch)
                    val isHidden = hiddenAmong(MergeScope.Source, chapters)
                    buildLoaded(
                        group,
                        anchor,
                        shown,
                        chapters,
                        pages,
                        idx,
                        flags.downloadedIds,
                        downloadFolderOwnerOf(viewNovel, listOf(viewNovel), anchor),
                        flags.marks,
                        chapters.numberHints(isHidden),
                        gapRows.gapPresent(),
                        isHidden,
                    ).copy(
                        copiesElsewhere = flags.copiesElsewhere(),
                        scanlators = filter.view,
                        duplicateEvidence = gapRows,
                    ).also { loaded ->
                        // Part of the shown list, so a page is fetched only while the page is on screen.
                        if (pageKey != null && isAnchorView && stored.isEmpty()) {
                            maybeFetchPage(viewNovel, pageKey, loaded.chapterFilters)
                        }
                    }
                }
            }
    }

    /** Page keys for the selector: "1".."N" for a `parsePage` source, distinct volume labels for a
     *  label-grouped one, or empty (single unpaged list, no selector). N reaches the highest numbered
     *  page stored, since an update stores every page it walked while [Novel.totalPages] stops below
     *  the first that failed (`walkNovelPages`); picking the failed one asks for it again. */
    private suspend fun computePages(novel: Novel): List<String> {
        val stored = chapterRepo.getDistinctPages(novel.id)
        val numbered = stored.mapNotNull { it.toLongOrNull() }
        val storedLast = if (numbered.size == stored.size) numbered.maxOrNull() ?: 0L else 0L
        // Held here too: a count stored before the write held it would build a page list with no end
        val last = Novel.heldPages(maxOf(novel.totalPages, storedLast))
        return when {
            last > 1L -> (1..last).map { it.toString() }
            stored.size > 1 -> stored
            else -> emptyList()
        }
    }

    /** Build the list's half of [NovelDetailsState.Loaded] from the [anchor] (identity, favorite, chapter-view
     *  flags) and the [viewNovel] whose metadata the header shows (== anchor for the unified view, the
     *  selected sibling otherwise). Sort/filter follow the anchor's flags, which carry the group's owner's.
     *  The chips and the picked chip come from [group], the one the rows were built for: the live group may
     *  have moved on. */
    private fun buildLoaded(
        group: EntryMergeGroupHost.GroupState,
        anchor: Novel,
        viewNovel: Novel,
        chapters: List<NovelChapter>,
        pages: List<String>,
        pageIndex: Int,
        downloadedChapterIds: Set<Long>,
        downloadFolderOwner: Novel?,
        marks: GroupMarks,
        numberHints: Map<Long, ChapterNumberHint.Hint>,
        // Every stored chapter of the view, filtered out, hidden or on another page, so none of them is a gap.
        present: ChapterGap.Present,
        isHidden: (NovelChapter) -> Boolean,
    ): NovelDetailsState.Loaded {
        val rows = shownRows(anchor, chapters, isHidden, downloadedChapterIds, marks)
        val view = rows.view
        val display = view.visible
        val sortDescending = anchor.effectiveSortDescending(novelPreferences)
        // When showing hidden, mark which displayed rows are hidden (dimmed + drives Hide/Unhide).
        val hiddenChapterIds = hiddenChapterIdsIn(display, view.showHidden, isHidden) { it.id }
        val isHiddenRow = { chapter: NovelChapter -> chapter.id in hiddenChapterIds }
        // A paged list holds one page, so its ends border the other pages, not chapters that are missing.
        val paged = pages.isNotEmpty()
        // The header total covers what the list itself would mark, so the two can never disagree, and
        // the pref hides both.
        val hideMissing = novelPreferences.hideMissingChapters().get()
        val missingChapterCount = if (hideMissing) {
            0
        } else {
            novelMissingChapterCount(display, sortDescending, present, paged, isHiddenRow)
        }
        val chapterListEntries = if (hideMissing) {
            display.map { NovelChapterListEntry.Item(it) }
        } else {
            buildNovelChapterListEntries(display, sortDescending, present, paged, isHiddenRow)
        }
        return NovelDetailsState.Loaded(
            novel = anchor,
            displayNovel = viewNovel,
            chapters = display,
            chapterListEntries = chapterListEntries,
            missingChapterCount = missingChapterCount,
            numberHints = numberHints,
            showHidden = view.showHidden,
            hiddenChapterIds = hiddenChapterIds,
            hasHiddenChapters = view.hasHidden,
            pages = pages,
            pageIndex = if (pages.isEmpty()) 0 else pageIndex.coerceIn(0, pages.lastIndex),
            downloadedChapterIds = downloadedChapterIds,
            downloadFolderOwner = downloadFolderOwner,
            marks = marks,
            resumeChapter = rows.resume,
            hasStarted = chapters.any { marks.isRead(it.id, it.read) },
            sorting = anchor.effectiveSorting(novelPreferences),
            sortDescending = sortDescending,
            readFilter = anchor.effectiveReadFilter(novelPreferences),
            bookmarkedFilter = anchor.effectiveBookmarkedFilter(novelPreferences),
            downloadedFilter = anchor.effectiveDownloadedFilter(novelPreferences),
            downloadedFilterLocked = basePreferences.downloadedOnly.get(),
            hideChapterTitles = anchor.effectiveHideChapterTitles(novelPreferences),
            showChapterThumbnail = anchor.effectiveShowChapterThumbnail(novelPreferences),
            mergeSources = mergeGroup.chipsOf(group),
            selectedSourceNovelId = group.selected,
            chapterSwipeActions = libraryPreferences.chapterSwipeActions(),
            storedRows = chapters,
            unfilteredRows = rows.unfiltered,
        )
    }

    /** Whether the screen takes its tint from the cover. Read once, like manga's. */
    val themeCoverBased = uiPreferences.themeCoverBased.get()

    /**
     * Seed the header tint from the cover, again whenever the cover changes. Computed whatever [themeCoverBased]
     * says, as manga's is, because the edit-info dialog tints from the cover either way.
     */
    private fun updateSeedColor(novel: Novel) {
        val url = novel.thumbnailUrl?.takeIf { it.isNotBlank() } ?: return
        if (novel.id <= 0L) return
        val cover = novel.asNovelCover(url)
        if (cover == seededCover) return
        seededCover = cover
        viewModelScope.launchIO {
            val color = EntryId.Novel(novel.id).seedColor(cover.url, cover.lastModified, novel.favorite) {
                context.extractCoverColor(cover)
            } ?: return@launchIO
            seedColor.value = Color(color)
        }
    }

    /** A first fetch checks the listing before a title change can move the download folder. */
    private suspend fun fetchAndSync(src: NovelSource, existing: Novel) {
        val sourceNovel = src.parseNovel(existing.url)
        val parsed = sourceNovel.toNovel(sourceId = src.id, favorite = existing.favorite)
        val target = existing.withDetails(parsed, libraryPreferences, StoredDetails.KEPT)
        syncOpenedChapters(
            sourceNovel,
            target,
            novelRepo,
            chapterRepo,
            libraryPreferences,
            syncRules,
            downloadManager,
        ) {
            val _ = storeRefreshedNovel(existing, parsed, novelRepo, libraryPreferences, downloadManager, coverCache)
        }
        if (sourceNovel.chapters.isNullOrEmpty() && sourceNovel.totalPages <= 1) throw NoChaptersException()
    }

    /** Lazily fetch a paged source's page when it has no stored rows yet. Skipped while a filter is
     *  active (0 rows may just mean the filter hid them, not that the page is unfetched) and once a
     *  page has been tried (an empty page must not re-fetch on every emission). A failed fetch is
     *  reported as a refresh's is, and picking the page again retries it. */
    private fun maybeFetchPage(novel: Novel, pageKey: String, filters: ChapterListFilters) {
        val src = resolvedSource ?: return
        if (filters.isActive) return
        if (!triedPages.add(pageKey)) return
        viewModelScope.launchIO {
            pagesLoading.update { it + 1 }
            try {
                src.parsePage(novel.url, pageKey)?.chapters?.takeIf { it.isNotEmpty() }?.let {
                    val synced = syncChaptersWithNovelSource(
                        it,
                        novel,
                        chapterRepo,
                        novelRepo,
                        libraryPreferences,
                        syncRules,
                        page = pageKey,
                        // Past the stored count is a page the last update failed on, as walkNovelPages reads it,
                        // so its chapters are new and the update's retry will find them already stored.
                        pageOpened = (pageKey.toLongOrNull() ?: 0L) > novel.totalPages,
                        novelDownloadManager = downloadManager,
                    )
                    queueNewChapters(filterChaptersForDownload.await(novel, synced.newChapters))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                failedPages.add(pageKey)
                val message = with(context) { e.refreshFailureMessage() }
                launchUI { snackbarHostState.showSnackbar(message) }
            } finally {
                reads.update { it + 1 }
                pagesLoading.update { it - 1 }
            }
        }
    }

    fun selectPage(index: Int) {
        val loaded = state.value as? NovelDetailsState.Loaded ?: return
        if (index < 0 || index >= loaded.pages.size) return
        val page = loaded.pages[index]
        val retry = failedPages.remove(page)
        if (retry) triedPages.remove(page)
        if (index == loaded.pageIndex) {
            // The shown list does not change, so it never asks again: the retry is asked for here.
            if (retry) maybeFetchPage(loaded.novel, page, loaded.chapterFilters)
            dismissDialog()
            return
        }
        clearSelection()
        pageIndex.value = index
        dismissDialog()
    }

    fun showPageSelectorDialog() = showDialog(NovelDetailsDialog.PageSelector)

    /** The download directory the details overflow's Open folder opens. */
    suspend fun viewedDownloadDir(): UniFile? {
        val owner = (state.value as? NovelDetailsState.Loaded)?.downloadFolderOwner ?: return null
        return downloadManager.findNovelDir(owner)
    }

    /** Counted off the download cache, which is in memory, so running it on every emission is cheap. */
    private fun downloadFolderOwnerOf(viewed: Novel?, group: List<Novel>, anchor: Novel): Novel? =
        downloadFolderOwner(viewed, group, { it.id == anchor.id }, { downloadManager.getDownloadCount(it) > 0 })

    /** Clears downloads for what the screen shows ([EntryMergeGroupHost.clearDownloadsTarget]). */
    fun showClearDownloadsDialog() {
        val loaded = state.value as? NovelDetailsState.Loaded ?: return
        showDialog(NovelDetailsDialog.ClearDownloads(mergeGroup.clearDownloadsTarget(loaded.novel.id)))
    }

    fun clearDownloads(novelIds: List<Long>) {
        appScope.launch {
            novelIds.forEach { id -> novelRepo.getById(id)?.let { downloadManager.awaitDeleteNovel(it) } }
        }
    }

    /** Opens the viewed source's settings: the selected chip's source on a merged novel, else its own. */
    fun showSourceSettings() {
        val loaded = state.value as? NovelDetailsState.Loaded ?: return
        val viewed =
            viewedNovelSource(loaded.displayNovel.id, loaded.novel.id, siblingSources.value, resolvedSource) ?: return
        if (viewed.settings == null) return
        showDialog(NovelDetailsDialog.SourceSettings(viewed))
    }

    // Shared split / remove / reorder actions. showManageSourcesDialog stays below: its body genuinely
    // diverges.
    val mergeActions = EntryMergeActionHost(
        scope = viewModelScope,
        appScope = appScope,
        snackbarHostState = snackbarHostState,
        context = context,
        group = mergeGroup,
        anchorId = { anchorNovelId },
        mergeManager = mergeManager,
        dismissDialog = ::dismissDialog,
        removal = removeNovelsFromLibrary,
        offerToDeleteDownloads = ::promptDeleteDownloadsOnRemoved,
        volumes = combineLocalVolumes,
    )

    /** Switch the chapter view between the unified list (null) and a single grouped source's list. */
    fun selectSource(novelId: Long?) = mergeGroup.selectSource(novelId)

    /** Header source label: the localized unified ("All") label for the merged all-view, else the source
     *  name. Resolved here (the model has the context) so the neutral-state mapping needs no composable. */
    fun headerSourceName(loaded: NovelDetailsState.Loaded): String =
        if (headerNamesWholeGroup(loaded.mergeSources.size, loaded.selectedSourceNovelId)) {
            context.stringResource(MR.strings.merge_unified)
        } else {
            loaded.sourceName
        }

    /** The library query for the header's source, or null where the header names the whole merged group. */
    fun headerSourceQuery(loaded: NovelDetailsState.Loaded): String? =
        if (headerNamesWholeGroup(loaded.mergeSources.size, loaded.selectedSourceNovelId)) {
            null
        } else {
            sourceKeyQuery(loaded.displayNovel.source)
        }

    fun showManageSourcesDialog() {
        viewModelScope.launchIO {
            val loaded = state.value as? NovelDetailsState.Loaded ?: return@launchIO
            if (loaded.mergeSources.size <= 1) return@launchIO
            val chapterLists = loaded.mergeSources.associate { it.id to chapterRepo.getByNovelId(it.id) }
            val withCounts = loaded.mergeSources.associateBy({ it.id }) {
                val isLocal = LocalNovelSource.isLocal(members[it.id]?.source)
                EntryManageSourceInfo(it.id, it.sourceName, chapterLists.getValue(it.id).size, isLocal)
            }
            // Order the rows by the same ranking aggregation uses, so the primary source opens on top even
            // under the global order (no override). memberRanking non-empty == override on.
            val memberRanking = mergeManager.overrideRankingMemberIds(anchorNovelId)
            val ranked = mergedChapterProvider.rankedMemberIds(withCounts.keys.toList(), memberRanking) {
                chapterLists.getValue(it)
            }
            val orderedSources = ranked.mapNotNull { withCounts[it] }
            showDialog(NovelDetailsDialog.ManageSources(orderedSources, memberRanking.isNotEmpty()))
        }
    }

    /** Stale-then-fresh: the cached list stays under a spinner while the sync runs, then the flow
     *  swaps in fresh rows. Read/bookmark are preserved by the sync. Deduped against concurrent runs.
     *
     *  For a paged source: [refreshNovelFromSource] refreshes page 1 + the page count and re-fetches
     *  the previously-last page through any newly-opened ones, and the page the user is viewing is
     *  re-fetched too if the walk didn't already cover it. Bounded, never a full fetch-all. */
    fun refresh() {
        val loaded = state.value as? NovelDetailsState.Loaded ?: return
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launchIO {
            isRefreshing.value = true
            try {
                val toDownload = java.util.Collections.synchronizedList(mutableListOf<NovelChapter>())
                // Only the anchor's own list has pages; the unified view has none.
                val viewedPage = loaded.pages.getOrNull(loaded.pageIndex)?.toLongOrNull()
                    ?.takeIf { loaded.selectedSourceNovelId == null || loaded.selectedSourceNovelId == loaded.novel.id }
                val firstError = try {
                    refreshMergeGroup(
                        anchor = {
                            runCatchingCancellable {
                                // A plugin that threw while loading is loaded again, as a reader Retry does.
                                val src = resolvedSource
                                    ?: RunSources(installer, sourceManager).get(loaded.novel.source)
                                        ?.also { anchorSource.value = SourceLookup.Resolved(it) }
                                    ?: throw installer.failures.value.unreachable(loaded.novel.source, context)
                                refreshNovel(src, loaded.novel, toDownload, viewedPage)
                            }
                        },
                        siblings = mergeGroup.relatedIds
                            .filter { it != loaded.novel.id }
                            .mapNotNull { novelRepo.getById(it) },
                        sourceOf = { siblingSources.value[it.id] },
                        refresh = { novel, src -> runCatchingCancellable { refreshNovel(src, novel, toDownload) } },
                    )
                } finally {
                    // Also when the page closes while a slow source loads: what the others stored is never new again.
                    val stored = toDownload.toList()
                    appScope.launchIO { queueNewChapters(stored) }
                }
                firstError?.let { e ->
                    // A local series whose folder is gone may have been renamed outside the app, so the folders
                    // holding its files are offered in place of the failure, as the manga details do; a failure
                    // of that question itself falls back to the refresh's own message.
                    val anchor = loaded.novel
                    val candidates = localSeriesRelink.offerAfterFailure(
                        StoredType.NOVELS,
                        anchor.id,
                        LocalNovelSource.isLocal(anchor.source),
                    )
                    if (candidates != null) {
                        showDialog(NovelDetailsDialog.RelinkSeries(anchor.title, candidates))
                        return@let
                    }
                    val message = with(context) { e.refreshFailureMessage() }
                    viewModelScope.launchUI { snackbarHostState.showSnackbar(message) }
                }
            } finally {
                reads.update { it + 1 }
                isRefreshing.value = false
            }
        }
    }

    private suspend fun queueNewChapters(eligible: List<NovelChapter>) {
        val wanted = newChapterDownloads.among(StoredType.NOVELS, eligible, { it.novelId }, { it.id })
        if (wanted.isNotEmpty()) downloadManager.downloadChapters(wanted)
    }

    /** Shared favorite-refresh: parseNovel + merge + sync page 1 + walk newly-opened pages. Bounded,
     *  never a full fetch-all. Returns the refreshed novel and adds the new chapters the
     *  download-new-chapters setting takes to [toDownload]; a failure is the caller's to report. Recorded
     *  as a contact, so a new chapter queued after it still waits out the source's delay. */
    private suspend fun refreshNovel(
        src: NovelSource,
        novel: Novel,
        toDownload: MutableList<NovelChapter>,
        viewedPage: Long? = null,
    ): Novel =
        sourceContacts.reaching(SourceKey.Novel(novel.source)) {
            refreshNovelFromSource(
                novel,
                src,
                chapterRepo,
                novelRepo,
                libraryPreferences,
                syncRules,
                coverCache,
                novelDownloadManager = downloadManager,
                manualFetch = true,
                viewedPage = viewedPage,
            )
        }.also { toDownload += filterChaptersForDownload.await(it.novel, it.newChapters) }.novel

    fun toggleFavorite() {
        viewModelScope.launchIO {
            val novel = (state.value as? NovelDetailsState.Loaded)?.novel ?: return@launchIO
            if (!novel.favorite) {
                // Warn on a similarly-named library novel before adding (mirrors MangaViewModel, pinned by
                // duplicatePrompt, which both adders' findDuplicates build through).
                novelLibraryAdder.findDuplicates(novel.id, novel.title)?.let { prompt ->
                    showDialog(NovelDetailsDialog.DuplicateNovel(prompt))
                    return@launchIO
                }
                addToLibrary(novel)
            } else {
                // No novel source keeps a remove confirm of its own, so this is always the shared one.
                val prompt = mergeGroup.removal(novel.id).prompt { false } as RemovalPrompt.Confirm
                showDialog(NovelDetailsDialog.RemoveFromLibrary(prompt.removal))
            }
        }
    }

    // On the app scope: the removal is several writes, and a page closed between them leaves a member half
    // removed. Only the downloads prompt needs the page.
    fun removeFromLibrary(novelIds: List<Long>) {
        appScope.launch {
            // A confirm left open while the entry left the library elsewhere does nothing.
            val targets = novelIds.filter { novelRepo.getById(it)?.favorite == true }
            if (targets.isEmpty()) return@launch
            val removed = removeNovelsFromLibrary.await(targets)
            viewModelScope.launchIO { promptDeleteDownloadsOnRemoved(removed) }
        }
    }

    private suspend fun promptDeleteDownloadsOnRemoved(removedIds: List<Long>) {
        snackbarHostState.offerToDeleteDownloads(
            context = context,
            removed = removedIds.mapNotNull { novelRepo.getById(it) },
            deleteScope = appScope,
            hasDownloads = { downloadManager.getDownloadCount(it) > 0 },
        ) { downloadManager.awaitDeleteNovel(it) }
    }

    /** Proceed with the add after the possible-duplicate dialog's "Add anyway". */
    fun addFavoriteAnyway() {
        viewModelScope.launchIO {
            val novel = (state.value as? NovelDetailsState.Loaded)?.novel ?: return@launchIO
            addToLibrary(novel)
        }
    }

    /**
     * Add-time grouping, through the adder's shared add sequence, filed in the group's categories so it
     * never asks. Only the picks the user chose: the duplicate list is fuzzy, so merging every match
     * would fuse distinct series.
     */
    fun addToExistingGroup(selectedIds: List<Long>) {
        val novel = (state.value as? NovelDetailsState.Loaded)?.novel ?: return
        appScope.launch { val _ = novelLibraryAdder.addToExistingGroup(novel.id, selectedIds) }
    }

    // A picker defers both writes to applyCategories, so backing out adds nothing.
    private suspend fun addToLibrary(novel: Novel) {
        val result = novelLibraryAdder.addStoredToLibrary(novel.id)
        if (result is AddFavoriteResult.NeedsCategoryChoice) {
            showDialog(NovelDetailsDialog.ChangeCategory(result.initialSelection))
        }
    }

    fun showChangeCategoryDialog() {
        viewModelScope.launchIO {
            val novel = (state.value as? NovelDetailsState.Loaded)?.novel ?: return@launchIO
            // No early return on an empty list: the shared picker answers that case with the prompt to
            // go and make one, where bailing here left the action doing nothing at all.
            val selection = novelLibraryAdder.categoryPickerPrompt(novel.id)
            showDialog(NovelDetailsDialog.ChangeCategory(selection))
        }
    }

    /**
     * The picker's confirm. It owes the favorite when the add deferred it here, and the same dialog
     * also serves an in-library novel changing its categories, which [NovelLibraryAdder.favoriteForAdd]
     * leaves alone rather than re-writing.
     */
    fun applyCategories(categoryIds: List<Long>) {
        val novel = (state.value as? NovelDetailsState.Loaded)?.novel ?: return
        appScope.launch { val _ = novelLibraryAdder.confirmAddCategories(novel.id, categoryIds) }
        dismissDialog()
    }

    fun showEditNovelInfoDialog() {
        showDialog(NovelDetailsDialog.EditInfo)
    }

    /** Apply Edit-info as a non-destructive overlay: store a value only when it differs from the source
     *  row (a blank field, or an Unknown status, stores nothing, so that field tracks the source again).
     *  The novels row is never touched, so Reset restores the source cleanly. Takes the neutral
     *  [EntryEditInfoUi] (as the manga side already does) and runs on the app scope, so a mid-write screen
     *  close does not drop the edit (mirrors MangaViewModel.saveMangaInfo, pinned by [overridesOver]). */
    fun saveNovelInfo(edited: EntryEditInfoUi) {
        val n = (state.value as? NovelDetailsState.Loaded)?.novel ?: return
        appScope.launch {
            setCustomNovelInfo.set(edited.toCustomNovelInfo(n))
        }
        dismissDialog()
    }

    /** Clear every override; the source row shows through again (no re-fetch needed, it was never overwritten). */
    fun resetNovelInfo() {
        val n = (state.value as? NovelDetailsState.Loaded)?.novel ?: return
        // On the app scope, as the save and manga's reset are, so leaving the screen cannot stop it halfway.
        appScope.launch { resetEntryInfo.await(EntryId.Novel(n.id)) }
        dismissDialog()
    }

    /**
     * Bound trackers eligible for "Fill from tracker", spanning the merge group: twin of the manga details
     * model's, pinned by [buildTrackerAutofillCandidates].
     */
    suspend fun autofillCandidates(): List<Pair<Track, Tracker>> {
        val novelId = (state.value as? NovelDetailsState.Loaded)?.novel?.id ?: return emptyList()
        return buildTrackerAutofillCandidates(getNovelTracks.awaitGroup(novelId).map { it.toUiTrack() }, trackerManager)
    }

    suspend fun fetchTrackerMetadata(track: Track, tracker: Tracker): TrackMangaMetadata =
        tracker.getMangaMetadata(track)

    suspend fun mergedSourceTags(): List<String>? =
        groupSourceTags(mergeGroup.relatedIds) { novelRepo.getById(it)?.genre }

    fun setSortMode(sort: Long) =
        changeChapterSettings { setNovelChapterFlags.awaitSetSortingModeOrFlipOrder(it, sort) }

    fun setExcludedScanlators(chosen: Set<String>) {
        val shown = (state.value as? NovelDetailsState.Loaded)?.scanlators?.excluded ?: return
        val targets = mergeGroup.state.value.viewedIds(novelId)
        appScope.launchIO {
            saveScanlatorFilter(
                targets,
                shown,
                chosen,
                chapterRepo::getExcludedScanlators,
                chapterRepo::setExcludedScanlators,
            )
        }
    }

    fun setReadFilter(read: Long) = changeChapterSettings { setNovelChapterFlags.awaitSetReadFilter(it, read) }

    fun setBookmarkedFilter(bookmarked: Long) =
        changeChapterSettings { setNovelChapterFlags.awaitSetBookmarkedFilter(it, bookmarked) }

    fun setDownloadedFilter(downloaded: Long) =
        changeChapterSettings { setNovelChapterFlags.awaitSetDownloadedFilter(it, downloaded) }

    fun setHideChapterTitles(hide: Boolean) =
        changeChapterSettings { setNovelChapterFlags.awaitSetHideTitles(it, hide) }

    fun setChapterThumbnail(show: Boolean) =
        changeChapterSettings { setNovelChapterFlags.awaitSetChapterThumbnail(it, show) }

    /**
     * Write the current view as the global chapter-settings default and drop this novel's overrides, and
     * with [applyToLibrary] every library novel's, as manga's setCurrentSettingsAsDefault does.
     */
    fun setChapterSettingsAsDefault(applyToLibrary: Boolean) {
        val loaded = state.value as? NovelDetailsState.Loaded ?: return
        viewModelScope.launch {
            // The settings outlive the screen, the snackbar doesn't
            appScope.launch {
                setNovelChapterFlags.awaitSetAsDefault(loaded.novel, applyToLibrary)
                chapterSettings.change(loaded.novel.id, mergeGroup.relatedIds.asList()) {
                    setNovelChapterFlags.awaitClearLocalOverrides(it)
                }
            }.join()
            snackbarHostState.showSnackbar(message = context.stringResource(MR.strings.chapter_settings_updated))
        }
    }

    fun resetChapterSettings() =
        changeChapterSettings { setNovelChapterFlags.awaitClearLocalOverrides(it) }

    /** Runs [change] on the novel as shown now, carrying its group's shared settings, then gives every other
     *  member the result, so a merged series keeps one setting (GroupChapterSettings). */
    private fun changeChapterSettings(change: suspend (Novel) -> Unit) {
        val n = (state.value as? NovelDetailsState.Loaded)?.novel ?: return
        // On the app scope, as manga's flag writes are, so a sheet closed with the screen still saves
        appScope.launch {
            chapterSettings.change(n.id, mergeGroup.relatedIds.asList(), change)
        }
    }

    fun showChapterSettingsDialog() = showDialog(NovelDetailsDialog.ChapterSettings)

    fun showSetFetchIntervalDialog() = showDialog(NovelDetailsDialog.SetFetchInterval)

    /** Links the series to the folder the user picked, on the app scope so a closed page does not cut the write
     *  off, then refreshes it there; the manga details do the same. */
    fun relinkSeries(folder: String) {
        val novel = (state.value as? NovelDetailsState.Loaded)?.novel ?: return
        appScope.launch {
            localSeriesRelink.relinkThenRefresh(
                StoredType.NOVELS,
                novel.id,
                folder,
                refresh = { refresh() },
                failed = {
                    viewModelScope.launchUI {
                        snackbarHostState.showSnackbar(context.stringResource(MR.strings.local_series_link_failed))
                    }
                },
            )
        }
    }

    /** Whether the interval can be chosen, which manga ties to the release-period restriction being on.
     *  Read once, as manga's is, rather than on every recomposition that builds the dialog. */
    val isUpdateIntervalEnabled =
        LibraryPreferences.MANGA_OUTSIDE_RELEASE_PERIOD in novelPreferences.novelUpdateRestrictions().get()

    /** A user-set interval is stored negative, as manga's; [days] 0 hands it back to the prediction. */
    fun setFetchInterval(days: Int) {
        val novel = (state.value as? NovelDetailsState.Loaded)?.intervalNovel ?: return
        // A settings save the dialog confirmed, so closing the page right after cannot drop it.
        appScope.launchIO {
            updateNovelFetchInterval(
                novel.copy(fetchInterval = -days),
                { chapterRepo.getByNovelId(novel.id, applyScanlatorFilter = true) },
                novelRepo,
            )
        }
    }

    fun showCoverDialog(volume: EntryChapterListItem.Volume?) = showDialog(NovelDetailsDialog.FullCover(volume))

    /** A rebuilt chapter list drops whatever it no longer holds, the range anchor included, so a write
     *  starts from the selection retained to the rows the page shows: [shown], which the screen's own
     *  filters (Only copies, a volume) narrow below this model's list. */
    private inline fun updateSelection(
        shown: List<Long>,
        crossinline transform: (SelectionState<Long>) -> SelectionState<Long>,
    ) {
        chapterSelection.update { transform(EntrySelection.retain(it, shown)) }
    }

    fun toggleSelection(chapterId: Long, fromLongPress: Boolean, shown: List<Long>) =
        updateSelection(shown) { selection ->
            if (fromLongPress) {
                EntrySelection.rangeOrToggle(selection, chapterId, shown)
            } else {
                EntrySelection.toggle(selection, chapterId)
            }
        }

    fun selectAll(shown: List<Long>) = updateSelection(shown) { EntrySelection.selectAll(it, shown) }

    fun toggleBlock(chapterIds: List<Long>) {
        val listed = (state.value as? NovelDetailsState.Loaded)?.chapters?.map { it.id } ?: return
        updateSelection(listed) { EntrySelection.toggleBlock(it, chapterIds) }
    }

    /** Ends the selection, as manga's does, whether or not [chapterIds] were the selected ones. */
    fun markChaptersRead(chapterIds: List<Long>, read: Boolean) {
        clearSelection()
        val loaded = state.value as? NovelDetailsState.Loaded ?: return
        setRead(loaded.chapters.filter { it.id in chapterIds }, read)
    }

    fun invertSelection(shown: List<Long>) = updateSelection(shown) { EntrySelection.invert(it, shown) }

    fun clearSelection() {
        chapterSelection.value = EntrySelection.clear()
    }

    // Read from the selection itself, since the state catches up with a selection only after it is made.
    private fun NovelDetailsState.Loaded.selectedRows(): List<NovelChapter> =
        chapterSelection.value.let { held -> chapters.filter { it.id in held } }

    private fun hiddenAmong(scope: MergeScope, listed: List<NovelChapter>, stitch: List<ChapterUnit> = emptyList()) =
        hiddenChaptersPref.get().hiddenRows(scope, listed, stitch) { members[it.novelId] ?: anchor }

    private fun List<NovelChapter>.numberHints(
        isHidden: (NovelChapter) -> Boolean,
    ): Map<Long, ChapterNumberHint.Hint> {
        return numberHintMemo.forOwners(
            this,
            id = { it.id },
            owner = { it.novelId },
            sourceOrder = { it.sourceOrder },
            number = { it.chapterNumber },
            name = { it.name },
            dateUpload = { it.dateUpload },
            isHidden = isHidden,
        )
    }

    fun hideSelected() = changeHidden(hides = true)

    fun unhideSelected() = changeHidden(hides = false)

    // Every copy the view's scope reaches, as a delete does, so a chapter hidden under All stays hidden when
    // another source comes to lead. On the app scope, so closing the page right after cannot drop it.
    private fun changeHidden(hides: Boolean) {
        val rows = (state.value as? NovelDetailsState.Loaded)?.selectedRows().orEmpty()
        clearSelection()
        if (rows.isEmpty()) return
        val owners = members
        mergeGroup.changeHidden(appScope, hiddenChaptersPref, hides) { group ->
            expandForDelete(group, rows, applyScanlatorFilter = false)
                .mapNotNullTo(HashSet()) { copy -> (owners[copy.novelId] ?: anchor)?.let(copy::hiddenKey) }
        }
    }

    fun toggleShowHidden() {
        showHiddenFlow.value = !showHiddenFlow.value
    }

    /** The one selected chapter's number dialog, by the rule manga shares ([EditChapterNumber]). */
    fun showChapterNumberDialog() {
        val loaded = state.value as? NovelDetailsState.Loaded ?: return
        loaded.selectedRows().singleOrNull()?.let { showChapterNumberDialog(it.id) }
    }

    /** A marked chapter's dialog opens on its hint's suggestion. */
    fun showChapterNumberDialog(chapterId: Long) {
        val loaded = state.value as? NovelDetailsState.Loaded ?: return
        val chapter = loaded.chapters.firstOrNull { it.id == chapterId } ?: return
        viewModelScope.launchIO {
            val edit = editChapterNumber.edit(
                StoredType.NOVELS,
                chapter.novelId,
                chapter.url,
                chapter.name,
                chapter.chapterNumber,
                loaded.numberHints[chapterId]?.suggestion,
            )
            showDialog(NovelDetailsDialog.ChapterNumber(edit))
        }
    }

    fun saveChapterNumber(edit: ChapterNumberEdit, number: Double?) {
        appScope.launch {
            editChapterNumber.save(edit, number)
            // A correction equal to the source's number changes no row, so nothing else re-reads the list.
            mergeActions.reread()
        }
        clearSelection()
    }

    fun markSelectedRead(read: Boolean) = withSelection { chapters -> setRead(chapters, read) }

    // On the app scope, as the read state's write is, so closing the page right after cannot drop it.
    fun bookmarkSelected(bookmark: Boolean) = withSelection { chapters ->
        appScope.launch { val _ = chapterRepo.setBookmarkBulk(expandToGroup(chapters).map { it.id }, bookmark) }.join()
    }

    /** Mark every chapter the list shows before the earliest selected one read, across all fetched pages
     *  of a paged source; expandToGroup folds it across the group. */
    fun markPreviousRead() {
        val loaded = state.value as? NovelDetailsState.Loaded ?: return
        val selected = loaded.selectedRows().mapTo(HashSet()) { it.id }
        clearSelection()
        viewModelScope.launchIO {
            val shown = if (loaded.pages.isEmpty()) loaded.chapters else shownAcrossPages(loaded)
            val previous = ReadingOrder.before(ReadingOrder.of(shown, loaded.sortDescending)) { it.id in selected }
            if (previous.isNotEmpty()) setRead(previous, read = true)
        }
    }

    /** A paged source's list holds one page, so its stored rows stand in for every page, shown as it would. */
    private suspend fun shownAcrossPages(loaded: NovelDetailsState.Loaded): List<NovelChapter> {
        val viewNovel = loaded.displayNovel
        val group = mergeGroup.state.value
        val chapters = chapterRepo.getByNovelId(viewNovel.id, applyScanlatorFilter = true)
        val siblings = group.ids.filter { it != viewNovel.id }
            .flatMap { chapterRepo.getByNovelId(it, applyScanlatorFilter = true) }
        val flags = group.novelRowFlags(chapters + siblings, chapters, mergedChapterProvider.stitchOf(viewNovel.id))
        val isHidden = hiddenAmong(MergeScope.Source, chapters)
        return shownRows(loaded.novel, chapters, isHidden, flags.downloadedIds, flags.marks).view.visible
    }

    private fun shownRows(
        anchor: Novel,
        chapters: List<NovelChapter>,
        isHidden: (NovelChapter) -> Boolean,
        downloadedChapterIds: Set<Long>,
        marks: GroupMarks,
    ) = novelShownRows(
        chapters,
        anchor,
        novelPreferences,
        showHiddenFlow.value,
        isHidden,
        downloadedChapterIds,
        marks,
        downloadedOnly = basePreferences.downloadedOnly.get(),
    )

    fun toggleChapterBookmark(chapter: NovelChapter) {
        // Toggled against what the row shows, which on a merged entry is the group's own state.
        val marks = (state.value as? NovelDetailsState.Loaded)?.marks ?: GroupMarks.NONE
        val target = !marks.isBookmarked(chapter.id, chapter.bookmark)
        // On the app scope, as the read state's write is, so closing the page right after cannot drop it.
        appScope.launchIO { val _ = chapterRepo.setBookmarkBulk(expandToGroup(listOf(chapter)).map { it.id }, target) }
    }

    fun markChapterRead(chapter: NovelChapter, read: Boolean) = setRead(listOf(chapter), read)

    /** Expand [chapters] to every grouped source's copy of the same merged chapters, so read /
     *  bookmark applies across the whole group. No-op when not merged. Mirrors
     *  MangaViewModel.expandToGroup, pinned by EntryMergeGroupHost.expandToGroup over the same stored stitch. */
    private suspend fun expandToGroup(chapters: List<NovelChapter>): List<NovelChapter> =
        mergeGroup.expandToGroup(chapters, { it.id }, ::groupStitch, ::groupChaptersIn)

    suspend fun copiesOf(chapters: List<NovelChapter>, duplicates: Map<Long, List<Long>>): List<NovelChapter> =
        mergeGroup.copiesOf(chapters, { it.id }, ::groupStitch, ::groupChaptersIn, duplicates)

    private suspend fun expandForDelete(
        group: EntryMergeGroupHost.GroupState,
        chapters: List<NovelChapter>,
        applyScanlatorFilter: Boolean = true,
    ) = mergeGroup.expandForDelete(group, chapters, { it.id }, ::groupStitch) {
        groupChaptersIn(it, group.ids, applyScanlatorFilter)
    }

    private suspend fun groupStitch() = mergedChapterProvider.stitchOf(mergeGroup.relatedIds.first())

    private suspend fun groupChaptersIn(
        ids: Set<Long>,
        members: LongArray = mergeGroup.relatedIds,
        applyScanlatorFilter: Boolean = false,
    ): List<NovelChapter> = members.flatMap { chapterRepo.getByNovelId(it, applyScanlatorFilter) }
        .filter { it.id in ids }

    /**
     * Marks [chapters] read or unread across the merge group, then pushes a read to bound trackers, through
     * [EntryAutoTrackOnMarkRead], the step shared with the manga details model. Its own coroutine, as
     * manga's is, so an Ask snackbar does not hold the selection open.
     */
    private fun setRead(chapters: List<NovelChapter>, read: Boolean) {
        val novel = (state.value as? NovelDetailsState.Loaded)?.novel ?: return
        viewModelScope.launch { autoTrackOnMarkRead.setRead(novel.id, chapters, read) }
    }

    private val autoTrackOnMarkRead = EntryAutoTrackOnMarkRead<NovelChapter>(
        appScope = appScope,
        context = context,
        snackbarHostState = snackbarHostState,
        trackerManager = trackerManager,
        trackPreferences = trackPreferences,
        expandToGroup = { expandToGroup(it) },
        writeRead = { chapters, read ->
            setNovelReadStatus.await(read, chapters) !is SetNovelReadStatus.Result.InternalError
        },
        ownerOf = NovelChapter::novelId,
        trackedWith = { getNovelTracks.groupIds(it) },
        trackedNumbers = { trackedChapterNumber.ofNovels(it) },
        refresh = { refreshNovelTracks.await(it) },
        pushProgress = { id, chapterNumber, read, confirm ->
            trackNovelChapter.await(context, id, chapterNumber, read, confirm = confirm)
        },
    )

    /** Row swipe, dispatched by the configured [LibraryPreferences.ChapterSwipeAction]. Twin of the manga
     *  path's `executeChapterSwipeAction`, pinned by [swipeDownloadAction], the download mapping both take. */
    fun chapterSwipe(chapter: NovelChapter, action: LibraryPreferences.ChapterSwipeAction) {
        when (action) {
            // Toggled against the row's shown state, so a chapter read on a grouped source turns unread.
            // A read or bookmark write ends the selection, as manga's does.
            LibraryPreferences.ChapterSwipeAction.ToggleRead -> {
                val marks = (state.value as? NovelDetailsState.Loaded)?.marks ?: GroupMarks.NONE
                markChapterRead(chapter, !marks.isRead(chapter.id, chapter.read))
                clearSelection()
            }
            LibraryPreferences.ChapterSwipeAction.ToggleBookmark -> {
                toggleChapterBookmark(chapter)
                clearSelection()
            }
            LibraryPreferences.ChapterSwipeAction.Download -> {
                val loaded = state.value as? NovelDetailsState.Loaded
                val downloadState = loaded?.downloadStateOf(chapter.id) ?: Download.State.NOT_DOWNLOADED
                onChapterDownloadAction(chapter, downloadState.swipeDownloadAction())
            }
            LibraryPreferences.ChapterSwipeAction.Disabled -> {}
        }
    }

    // Taken and ended at the tap, as manga's verbs are, so a second tap or a late clear acts on no other rows.
    private inline fun withSelection(crossinline block: suspend (List<NovelChapter>) -> Unit) {
        val loaded = state.value as? NovelDetailsState.Loaded ?: return
        val chapters = loaded.selectedRows()
        clearSelection()
        if (chapters.isNotEmpty()) viewModelScope.launchIO { block(chapters) }
    }

    fun onChapterDownloadAction(chapter: NovelChapter, action: ChapterDownloadAction) {
        val view = mergeGroup.state.value
        viewModelScope.launch {
            // The queueing outlives the screen, the add to library prompt doesn't, as on manga
            appScope.launch {
                val chapters = rowDownloadChapters(action, listOf(chapter), downloadCopiesOf(listOf(chapter))) { it.id }
                downloadManager.runChapterAction(action, chapters) { expandForDelete(view, listOf(chapter)) }
            }.join()
            // An explicit download ends the selection, as manga's does; Start now leaves it.
            if (action == ChapterDownloadAction.START) clearSelection()
            if (action == ChapterDownloadAction.START || action == ChapterDownloadAction.START_NOW) {
                promptAddToLibraryOnFirstDownload()
            }
        }
    }

    fun downloadSelected() = withSelection {
        appScope.launch { downloadManager.downloadChapters(downloadCopiesOf(it)) }.join()
        promptAddToLibraryOnFirstDownload()
    }

    private fun promptAddToLibraryOnFirstDownload() {
        viewModelScope.launchIO {
            addToLibraryOffer.afterDownload(
                isInLibrary = { (state.value as? NovelDetailsState.Loaded)?.novel?.favorite != false },
                add = ::toggleFavorite,
            )
        }
    }

    /**
     * Every row the viewed list holds, unfiltered and in its shown order. A paged source's view holds one
     * page, so its own stored rows stand in for every page; an unpaged view already holds them all.
     */
    private suspend fun storedViewRows(loaded: NovelDetailsState.Loaded): List<NovelChapter> {
        val rows = if (loaded.pages.isEmpty()) {
            loaded.storedRows
        } else {
            chapterRepo.getByNovelId(loaded.displayNovel.id, applyScanlatorFilter = true)
        }
        val ascending = rows.sortedWith(readingOrderComparator(loaded.novel, novelPreferences))
        return if (loaded.sortDescending) ascending.asReversed() else ascending
    }

    /** Toolbar download dropdown. Selection logic is shared with the library. */
    fun runDownloadAction(action: DownloadAction) {
        viewModelScope.launchIO {
            val loaded = state.value as? NovelDetailsState.Loaded ?: return@launchIO
            // The view's rows, not the anchor's own: on a merged entry the All chip lists whichever
            // source won the dedup, so downloading the anchor's chapters fetched ones the user was not
            // looking at and left every visible row undownloaded.
            val available = DownloadCandidates.rows(
                shown = loaded.chapters,
                stored = storedViewRows(loaded),
                skipFiltered = novelPreferences.readerSkipFiltered().get(),
            )
            // The view's set also holds a merged chapter's copies on other sources; the probe adds the
            // pages a paged source is not showing.
            val downloadedIds = loaded.downloadedChapterIds + downloadedIdsFor(available)
            val queued = downloadManager.queueState.value.mapTo(HashSet()) { it.chapterId }
            val queuedIds = available.mapNotNullTo(HashSet()) { row ->
                row.id.takeIf { DownloadCandidates.isQueuedCopy(loaded.downloadTargets, row.id, queued::contains) }
            }
            // Every copy the view's scope reaches, which a merged row is judged by.
            val view = mergeGroup.state.value
            val copies = expandForDelete(view, available)
            val targets = selectChaptersForDownloadAction(
                available,
                loaded.sortDescending,
                action,
                downloadedIds + queuedIds,
                loaded.marks,
                hiddenAmong(view.mergeScope, copies, groupStitch()),
            )
            if (targets.isNotEmpty()) {
                appScope.launch { downloadManager.downloadChapters(downloadCopiesOf(targets)) }.join()
                clearSelection()
                promptAddToLibraryOnFirstDownload()
            }
        }
    }

    /** [chapters] as the copies a download fetches: a row whose plugin is gone takes an installed one's copy. */
    private suspend fun downloadCopiesOf(chapters: List<NovelChapter>): List<NovelChapter> {
        val targets = (state.value as? NovelDetailsState.Loaded)?.downloadTargets ?: DownloadTargets.OWN
        return targets.of(chapters, { it.id }) { ids -> groupChaptersIn(ids, applyScanlatorFilter = true) }
    }

    /** Confirm before bulk-deleting the selected downloads (parity with manga); confirm calls
     *  [deleteChapters]. */
    fun deleteSelected() {
        val loaded = state.value as? NovelDetailsState.Loaded ?: return
        val chapters = loaded.selectedRows()
        if (chapters.isNotEmpty()) showDialog(NovelDetailsDialog.DeleteChapters(chapters))
    }

    fun deleteChapters(chapters: List<NovelChapter>) {
        // Expanded first: the row is downloaded when ANY copy holds the file, so deleting only the
        // shown copy would leave the row still reading as downloaded.
        // Outlives the screen, which the delete dialog usually closes along with
        val view = mergeGroup.state.value
        appScope.launch { downloadManager.deleteChapters(expandForDelete(view, chapters)) }
        clearSelection()
        dismissDialog()
    }

    fun dismissDialog() {
        wordCountJob?.cancel()
        dialog.value = null
    }

    private var wordCountJob: Job? = null

    /** How many chapters the open word count has read, apart from the page's state so a tick rebuilds no rows. */
    val wordCountChecked: StateFlow<Int>
        field = MutableStateFlow(0)

    /** The Export as EPUB dialog, told how many of the novel's chapters are on the device to put in a book. */
    fun showExportDialog() {
        val loaded = state.value as? NovelDetailsState.Loaded ?: return
        showDialog(
            NovelDetailsDialog.ExportEpub(
                onDevice = null,
                total = 0,
                missing = emptyList(),
                // A novel set to translate has what is kept to export, whether or not an engine is set up now
                translates = translation.translates(loaded.novel.viewerFlags),
            ),
        )
        viewModelScope.launchIO {
            val scope = downloadedTexts.chaptersOf(loaded.novel.id, sourceScoped = false)
            exportCounted = scope.onDisk
            dialog.update {
                (it as? NovelDetailsDialog.ExportEpub)?.copy(
                    onDevice = scope.onDisk.size,
                    total = scope.total,
                    missing = scope.missing,
                )
                    ?: it
            }
        }
    }

    /** Queues the chapters an export would leave out, so a later export holds the whole novel. */
    fun downloadMissingForExport(missing: List<NovelChapter>) {
        dismissDialog()
        appScope.launchIO { downloadManager.downloadChapters(missing) }
    }

    // The chapters on the device as the Export dialog counted them, which its positions index.
    private var exportCounted: List<NovelChapter> = emptyList()

    /**
     * The chapters the Export dialog's [from] and [to] positions name, by id, or null when [from] names none it
     * counted (0 is all). Resolved as the range is picked, since a recount after the process dies can shift one.
     */
    fun exportRun(from: Int, to: Int): EpubRun? {
        val first = exportCounted.getOrNull(from - 1) ?: return null
        return EpubRun(from, first.id, (exportCounted.getOrNull(to - 1) ?: exportCounted.last()).id)
    }

    /**
     * Writes the novel to [target], [run]'s chapters or, when null, all on the device. The picker's answer can
     * reach a model rebuilt after the process died, before it loads, so this reads neither the page nor the dialog.
     * [agreed] is what the ask before the picker named, null when there was none; engines that charge now and are not
     * among them are asked about first, unless every chapter is translated already. [pickedSince] is when the picker
     * opened.
     */
    fun exportEpub(
        target: Uri,
        includePictures: Boolean,
        run: EpubRun?,
        mode: EpubTextMode,
        agreed: Payees?,
        pickedSince: Long,
    ) {
        dismissDialog()
        exportCheck = appScope.launchIO {
            if (mode != EpubTextMode.ORIGINAL) {
                val onDevice = downloadedTexts.chaptersOf(novelId, sourceScoped = false).onDisk
                val chosen = run?.let { chaptersInRun(onDevice, it, NovelChapter::id) } ?: onDevice
                val billing = try {
                    exportBilling(chosen, agreed)
                } catch (e: CancellationException) {
                    // Called off, the file picked for it goes, as at a no to the ask
                    withContext(NonCancellable) { val _ = deleteUnwritten(context, target, pickedSince) }
                    throw e
                }
                if (billing != null) {
                    exportAsk.value = ExportAsk(includePictures, run, mode, chosen.size, billing, target, pickedSince)
                    return@launchIO
                }
            }
            NovelEpubExportWorker.start(
                context,
                listOf(novelId),
                target,
                toFolder = false,
                includePictures,
                run,
                mode,
                agreed?.joined,
                pickedSince,
            )
        }
    }

    /**
     * A translated export an engine that bills would pay for, waiting on the user's yes; [target] is the file already
     * picked, when the engines changed since an earlier yes, by a picker opened at [pickedSince].
     */
    data class ExportAsk(
        val includePictures: Boolean,
        val run: EpubRun?,
        val mode: EpubTextMode,
        val count: Int,
        val billing: Billing,
        val target: Uri? = null,
        val pickedSince: Long = 0,
    )

    val exportAsk: StateFlow<ExportAsk?>
        field = MutableStateFlow<ExportAsk?>(null)

    /** Whether an export's chapters are being read for anything to pay for, which on a long novel takes a while. */
    val isCheckingExport: StateFlow<Boolean>
        field = MutableStateFlow(false)

    private var exportCheck: Job? = null

    /** Calls off the export [isCheckingExport] is up for. */
    fun cancelExportCheck() {
        exportCheck?.cancel()
    }

    // What an export of [chapters] would pay beyond what was [agreed] to, null for nothing
    private suspend fun exportBilling(chapters: List<NovelChapter>, agreed: Payees? = null): Billing? {
        val billing = translationActions.billing(StoredType.NOVELS)
            ?.takeUnless { TranslationPlanning.covers(agreed, it.payees) } ?: return null
        isCheckingExport.value = true
        return try {
            billing.takeIf { exportedChapters.waitForTranslate(chapters) }
        } finally {
            isCheckingExport.value = false
        }
    }

    /** Asks about exporting [run] in [mode] first where it must be ([exportAsk]), else goes on to [pick] its file. */
    fun askBeforeExport(includePictures: Boolean, run: EpubRun?, mode: EpubTextMode, pick: () -> Unit) {
        if (exportCheck?.isActive == true) return
        val chosen = run?.let { chaptersInRun(exportCounted, it, NovelChapter::id) } ?: exportCounted
        dismissDialog()
        exportCheck = viewModelScope.launch {
            // Off Main: each chapter is read as the book would be, until one has something to pay for
            val billing = if (mode == EpubTextMode.ORIGINAL) null else withIOContext { exportBilling(chosen) }
            if (billing == null) {
                pick()
            } else {
                exportAsk.value = ExportAsk(includePictures, run, mode, chosen.size, billing)
            }
        }
    }

    /** The ask answered yes, its export about to start. */
    fun confirmExportAsk() {
        exportAsk.value = null
    }

    /** The ask answered no: a file picked for it, which the picker made empty, goes too. */
    fun dismissExportAsk() {
        val ask = exportAsk.value ?: return
        exportAsk.value = null
        ask.target?.let { appScope.launchIO { val _ = deleteUnwritten(context, it, ask.pickedSince) } }
    }

    /**
     * Counts the words of every downloaded chapter in the scope the reader opens (the chip's source, or
     * the whole group), off the main thread, showing progress and then the result in the dialog.
     */
    fun showWordCountDialog() {
        val loaded = state.value as? NovelDetailsState.Loaded ?: return
        wordCountJob?.cancel()
        wordCountChecked.value = 0
        showDialog(NovelDetailsDialog.WordCount(chaptersToCount = null))
        wordCountJob = viewModelScope.launchIO {
            val scope = downloadedTexts.chaptersOf(
                loaded.selectedSourceNovelId ?: loaded.novel.id,
                sourceScoped = loaded.selectedSourceNovelId != null,
            )
            updateWordCount { it.copy(chaptersToCount = scope.onDisk.size) }
            var totalWords = 0L
            var counted = 0
            var unreadable = 0
            var checked = 0
            downloadedTexts.readEach(scope.onDisk) { _, text ->
                if (text != null) {
                    totalWords += NovelWords.countSpaced(text)
                    counted++
                } else {
                    unreadable++
                }
                checked++
                wordCountChecked.value = checked
            }
            val result = NovelWordDensity(totalWords, counted, scope.total, unreadable)
            updateWordCount { it.copy(result = result) }
        }
    }

    private inline fun updateWordCount(
        crossinline transform: (NovelDetailsDialog.WordCount) -> NovelDetailsDialog.WordCount,
    ) = dialog.update { (it as? NovelDetailsDialog.WordCount)?.let(transform) ?: it }

    /** Raise the migrate dialog for the duplicate the user picked, onto this novel. Both rows already
     *  exist, so there is nothing to materialize first. */
    fun startMigrate(duplicateId: Long) {
        val loaded = state.value as? NovelDetailsState.Loaded ?: return
        showDialog(NovelDetailsDialog.Migrate(currentId = duplicateId, targetId = loaded.novel.id))
    }

    /** Translate, Translate again and Delete translation for picked chapters; a merged series shares the switch. */
    val translationVerbs = ChapterTranslationVerbs.of<NovelChapter>(
        translationActions,
        StoredType.NOVELS,
        viewModelScope,
        appScope,
        snackbarHostState,
        context,
        ::clearSelection,
        members = { mergeGroup.relatedIds.asList() },
        picked = { it.toPicked() },
        mergeScope = { mergeGroup.state.value.mergeScope },
    )

    /** Queues the chapters of the viewed list that are on the device, as Translate downloaded does. */
    fun translateDownloaded() {
        val loaded = state.value as? NovelDetailsState.Loaded ?: return
        translationVerbs.translate(loaded.unfilteredRows.filter { it.id in loaded.downloadedChapterIds }, again = false)
    }

    /** Queues the selected chapters, deleting their translations first when [again]. */
    fun translateSelected(again: Boolean) {
        val loaded = state.value as? NovelDetailsState.Loaded ?: return
        translationVerbs.translate(loaded.selectedRows(), again)
    }

    fun deleteSelectedTranslations() {
        val loaded = state.value as? NovelDetailsState.Loaded ?: return
        translationVerbs.delete(loaded.selectedRows())
    }

    /** A dialog opens over a loaded page only, which every verb raising one assumes. */
    private fun showDialog(next: NovelDetailsDialog) {
        if (state.value is NovelDetailsState.Loaded) dialog.value = next
    }
}

private fun EntryEditInfoUi.toCustomNovelInfo(source: Novel) =
    overridesOver(source.toEntryEditInfoUi(emptyList()), NovelStatusCode.UNKNOWN.toLong()).let {
        CustomNovelInfo(
            novelId = source.id,
            title = it.title,
            author = it.author,
            artist = it.artist,
            description = it.description,
            genre = it.genre,
            status = it.status,
            thumbnailUrl = it.thumbnailUrl,
            altTitles = it.altTitles,
        )
    }

sealed interface NovelDetailsState {
    data object Loading : NovelDetailsState

    /** The opened id has no row: the novel was removed since the page was opened from it. */
    data object NotFound : NovelDetailsState

    @Immutable
    data class Loaded(
        /** Identity + favorite key. */
        val novel: Novel,
        /** Metadata shown in the header. Equals [novel] for a single source; the merge seam
         *  repoints it at the selected source. */
        val displayNovel: Novel,
        val chapters: List<NovelChapter>,
        /** The rendered chapter list: chapters interleaved with "N missing chapters" separators.
         *  When the hide-missing pref is on, holds only the chapters. */
        val chapterListEntries: List<NovelChapterListEntry> = emptyList(),
        /** Total missing chapters across the whole visible list; drives the header warning (> 0). */
        val missingChapterCount: Int = 0,
        /** The chapters whose number is out of line with their own source's list, by chapter id. */
        val numberHints: Map<Long, ChapterNumberHint.Hint> = emptyMap(),
        /** True while hidden chapters are temporarily shown (dimmed). */
        val showHidden: Boolean = false,
        /** Ids of the displayed rows that are hidden (only non-empty when [showHidden]); drives dimming
         *  and whether the selection offers Hide vs Unhide. */
        val hiddenChapterIds: Set<Long> = emptySet(),
        /** Any chapter in this novel is hidden; gates the "Show hidden chapters" toolbar toggle. */
        val hasHiddenChapters: Boolean = false,
        /** Page keys for the selector; empty when the source is single/unpaged (selector hidden). */
        val pages: List<String> = emptyList(),
        val pageIndex: Int = 0,
        val isPageLoading: Boolean = false,
        val isRefreshing: Boolean = false,
        /** Which of the model's reads of the stored rows this list came from. */
        val read: Int = 0,
        /** Live download-queue states by chapter id (queued/downloading/error only; a finished
         *  download is read from [downloadedChapterIds]). */
        val downloadStates: Map<Long, Download.State> = emptyMap(),
        /** Chapter ids downloaded on disk, from NovelDownloadCache.
         *  A finished download shows DOWNLOADED via membership here, not a queue state. */
        val downloadedChapterIds: Set<Long> = emptySet(),
        /** Whose folder Open folder opens; null hides it and Clear downloads. See downloadFolderOwner. */
        val downloadFolderOwner: Novel? = null,
        /** Read and bookmarked as the merge group answers them, so a chapter read on another source reads
         *  as read here. */
        val marks: GroupMarks = GroupMarks.NONE,
        /** Bound tracks on trackers the sheet offers; drives the details action-row Tracking button. */
        val trackingCount: Int = 0,
        /** Whether the sheet offers any tracker; without one the Tracking button opens tracker settings. */
        val hasLoggedInTrackers: Boolean = false,
        /** Non-destructive edit-info overlay; the display applies it over [displayNovel] (the raw novel
         *  stays source-accurate). Null when the novel has no edits. */
        val customInfo: CustomNovelInfo? = null,
        /** The selected source chip's own overlay, which only its cover takes (`shownNovel`). */
        val chipCustomInfo: CustomNovelInfo? = null,
        val dialog: NovelDetailsDialog? = null,
        val selection: Set<Long> = emptySet(),
        val resumeChapter: NovelChapter? = null,
        val hasStarted: Boolean = false,
        /** Cover-derived tint, null until extracted. Always extracted, since edit info tints from it; the
         *  screen applies it only when cover theming is on. */
        val seedColor: Color? = null,
        /** Resolved source name, and [webPage], the viewed member's own page as its source addresses it. */
        val sourceName: String = "",
        val webPage: EntryWebPage? = null,
        /** Whether the viewed source exposes settings; gates the overflow item that opens them. */
        val sourceHasSettings: Boolean = false,
        /** The viewed source's id when its plugin is installed; null hides the header's Browse. */
        val browsableSourceId: String? = null,
        /** Whether the viewed member's plugin is installed; see [novelSourceState]. */
        val sourceState: EntrySourceState = EntrySourceState.Installed,
        /** The installed member the All view serves in place of an anchor whose plugin is gone, else null;
         *  see [unifiedViewMember]. */
        val servedNovel: Novel? = null,
        /** The copy each row's download fetches; only the All view moves one off a missing plugin. */
        val downloadTargets: DownloadTargets = DownloadTargets.OWN,
        /** A row a reader opens as another source's copy, to that copy, which its translation is kept under
         *  ([GroupChapterFlags.copiesElsewhere]). */
        val copiesElsewhere: Map<Long, NovelChapter> = emptyMap(),
        /** Every member of a merged series in group order, watched live, on the All view only; empty otherwise. */
        val groupNovels: List<Novel> = emptyList(),
        // Resolved (per-novel or global-default) chapter view settings.
        val sorting: Long = NovelChapterFlags.SORTING_SOURCE,
        val sortDescending: Boolean = true,
        val scanlators: ScanlatorFilterView = ScanlatorFilterView(emptySet(), emptySet()),
        val readFilter: Long = 0L,
        val bookmarkedFilter: Long = 0L,
        val downloadedFilter: Long = 0L,
        /** The global Downloaded only switch is on, which forces the downloaded filter and locks it. */
        val downloadedFilterLocked: Boolean = false,
        val hideChapterTitles: Boolean = false,
        val showChapterThumbnail: Boolean = false,
        /** Source-switcher chips for a merged group (empty/single = not merged, chips hidden). */
        val mergeSources: List<EntryMergeSource> = emptyList(),
        /** The selected source chip's novelId; null = the unified ("All") view. */
        val selectedSourceNovelId: Long? = null,
        val chapterSwipeActions: ChapterSwipeActions = ChapterSwipeActions.DISABLED,
        /** The viewed list's rows before hiding, filters and sort (one page on a paged source). Not drawn:
         *  the download action reads it. */
        val storedRows: List<NovelChapter> = emptyList(),
        /** [storedRows] with hidden ones dropped unless they are shown, before the filters and sort. */
        val unfilteredRows: List<NovelChapter> = emptyList(),
        /** All stored chapters of the selected sources, including excluded groups and other pages. */
        val duplicateEvidence: List<NovelChapter> = storedRows,
    ) : NovelDetailsState {
        /** Whose update interval the page shows and sets: the All view's served member, else the anchor. */
        val intervalNovel: Novel get() = servedNovel ?: novel

        /** The filters the list applies, with the Downloaded only switch folded in. */
        val chapterFilters: ChapterListFilters
            get() = novelChapterListFilters(readFilter, bookmarkedFilter, downloadedFilter, downloadedFilterLocked)

        /** A chapter's download state: a live queue state if present, else DOWNLOADED / NOT_DOWNLOADED
         *  from the on-disk cache. */
        fun downloadStateOf(chapterId: Long): Download.State {
            // A row whose download fetches another source's copy follows that copy through the queue.
            val queued = downloadTargets.queuedFor(chapterId, downloadStates::get)
            return downloadStateOf(queued) { chapterId in downloadedChapterIds }
        }
    }
}

sealed interface NovelDetailsDialog {
    data class ChangeCategory(
        val initialSelection: List<CheckboxState.State<Category>>,
    ) : NovelDetailsDialog

    data object EditInfo : NovelDetailsDialog

    data class DuplicateNovel(val prompt: DuplicatePrompt<NovelWithChapterCount, String>) : NovelDetailsDialog

    data class DeleteChapters(val chapters: List<NovelChapter>) : NovelDetailsDialog

    data class ChapterNumber(val edit: ChapterNumberEdit) : NovelDetailsDialog

    data object ChapterSettings : NovelDetailsDialog
    data object SetFetchInterval : NovelDetailsDialog

    /** A local series whose folder is gone, and the folders holding its files it may be linked to. */
    data class RelinkSeries(val title: String, val candidates: List<String>) : NovelDetailsDialog
    data object PageSelector : NovelDetailsDialog
    data class SourceSettings(val source: NovelSource) : NovelDetailsDialog

    /**
     * [chaptersToCount] is null until the chapters on disk are known, [result] until they are counted. How many
     * are read so far is [NovelDetailsViewModel.wordCountChecked].
     */
    data class WordCount(
        val chaptersToCount: Int?,
        val result: NovelWordDensity? = null,
    ) : NovelDetailsDialog

    /** [onDevice] is null until the chapters on the device are counted. */
    data class ExportEpub(
        val onDevice: Int?,
        val total: Int,
        val missing: List<NovelChapter>,
        val translates: Boolean = false,
    ) : NovelDetailsDialog

    data class ClearDownloads(val target: ClearDownloadsTarget) : NovelDetailsDialog
    data class RemoveFromLibrary(val removal: DetailsRemoval) : NovelDetailsDialog
    data class FullCover(val volume: EntryChapterListItem.Volume?) : NovelDetailsDialog
    data class ManageSources(
        val sources: List<EntryManageSourceInfo>,
        val isOverridden: Boolean,
    ) : NovelDetailsDialog

    /** Migrating the library's copy onto this one, both already stored by id. Replaces
     *  [DuplicateNovel] in the same slot, as the manga twin does. */
    data class Migrate(val currentId: Long, val targetId: Long) : NovelDetailsDialog
}

/**
 * The viewed member's own source: a sibling's from [siblings], which holds only installed plugins, and
 * [anchorSource] only for the anchor itself. A sibling whose plugin is gone has none, never the anchor's.
 */
internal fun <S> viewedNovelSource(viewedId: Long, anchorId: Long, siblings: Map<Long, S>, anchorSource: S?): S? =
    siblings[viewedId] ?: anchorSource.takeIf { viewedId == anchorId }

/**
 * A sibling's plugins are looked up before its chip can be picked, so no source there means missing.
 * The anchor's is looked up after the page first loads, so it counts as missing only once [anchorMissing].
 */
internal fun <S> novelSourceState(viewedSource: S?, isAnchorView: Boolean, anchorMissing: Boolean): EntrySourceState =
    if (viewedSource == null &&
        (!isAnchorView || anchorMissing)
    ) {
        EntrySourceState.Missing
    } else {
        EntrySourceState.Installed
    }

/** A view's loaded rows, rendered again on each tick that changes what they show but not which they are. */
private typealias RenderRows = suspend () -> NovelDetailsState.Loaded
