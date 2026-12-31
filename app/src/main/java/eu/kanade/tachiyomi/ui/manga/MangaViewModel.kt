package eu.kanade.tachiyomi.ui.manga

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.util.fastAny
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
import eu.kanade.core.preference.asState
import eu.kanade.core.util.addOrRemove
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.chapter.interactor.GetAvailableScanlators
import eu.kanade.domain.chapter.interactor.SetReadStatus
import eu.kanade.domain.chapter.model.applyFilters
import eu.kanade.domain.manga.interactor.GetExcludedScanlators
import eu.kanade.domain.manga.interactor.GetPagePreviews
import eu.kanade.domain.manga.interactor.SetExcludedScanlators
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.manga.model.PagePreview
import eu.kanade.domain.manga.model.chaptersFiltered
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.track.interactor.RefreshTracks
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.presentation.manga.DownloadAction
import eu.kanade.presentation.manga.components.ChapterDownloadAction
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.model.TrackMangaMetadata
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.PagePreviewSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.getNameForMangaInfo
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.MetadataSource
import eu.kanade.tachiyomi.source.online.all.EHentai
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.util.chapter.getNextUnread
import exh.debug.DebugToggles
import exh.eh.EHentaiUpdateHelper
import exh.favorites.removeGallery
import exh.metadata.metadata.RaisedSearchMetadata
import exh.metadata.metadata.base.FlatMetadata
import exh.pagepreview.previewChapterOf
import exh.source.ExhPreferences
import exh.source.getMainSource
import exh.source.isEhBasedManga
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import mihon.domain.chapter.interactor.FilterChaptersForDownload
import mihon.domain.source.interactor.UpdateMangaFromRemote
import reikai.data.coil.extractCoverColor
import reikai.data.coil.seedColor
import reikai.data.local.CombineLocalVolumes
import reikai.data.local.LocalSeriesRelink
import reikai.data.updateerror.refreshFailureMessage
import reikai.domain.chapter.ChapterNumberEdit
import reikai.domain.chapter.ChapterNumberHint
import reikai.domain.chapter.DownloadCandidates
import reikai.domain.chapter.EditChapterNumber
import reikai.domain.chapter.ReadingOrder
import reikai.domain.chapter.groupsExcluded
import reikai.domain.chapter.hiddenChapterKey
import reikai.domain.chapter.hiddenKey
import reikai.domain.chapter.hiddenRows
import reikai.domain.chapter.hiding
import reikai.domain.chapter.unhiding
import reikai.domain.download.SourceContacts
import reikai.domain.download.downloadStateOf
import reikai.domain.download.rowDownloadChapters
import reikai.domain.download.swipeDownloadAction
import reikai.domain.entry.EntryId
import reikai.domain.entry.ResetEntryInfo
import reikai.domain.library.StoredType
import reikai.domain.library.chapterSwipeActions
import reikai.domain.manga.GetTracksInGroup
import reikai.domain.manga.MangaChapterSettings
import reikai.domain.manga.MangaMergeManager
import reikai.domain.manga.MangaPreferences
import reikai.domain.manga.MergedChapterProvider
import reikai.domain.manga.RemoveMangaFromLibrary
import reikai.domain.manga.downloadedChapterIds
import reikai.domain.manga.inReadingOrder
import reikai.domain.manga.mismatchedSource
import reikai.domain.manga.withGroupChapterFlags
import reikai.domain.merge.ChapterGap
import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.DetailsRemoval
import reikai.domain.merge.DownloadTargets
import reikai.domain.merge.GroupChapterFlags
import reikai.domain.merge.MergeScope
import reikai.domain.merge.NewChapterDownloads
import reikai.domain.merge.RemovalPrompt
import reikai.domain.merge.gapPresent
import reikai.domain.merge.mergeMemberName
import reikai.domain.merge.refreshMergeGroup
import reikai.domain.merge.toGapNeighbour
import reikai.domain.recommendation.PrepareRecommendationAssembly
import reikai.domain.recommendation.RecommendationAssembly
import reikai.domain.recommendation.ReikaiRecommendationPreferences
import reikai.domain.recommendation.RelatedLibraryKeys
import reikai.domain.recommendation.RelatedMangaCache
import reikai.domain.recommendation.RelatedMangaCandidate
import reikai.domain.recommendation.RelatedMangasLoader
import reikai.domain.recommendation.RelatedPlacement
import reikai.domain.recommendation.RelatedPool
import reikai.domain.recommendation.isInLibrary
import reikai.domain.recommendation.localIdOf
import reikai.domain.recommendation.taste.RefreshTrackerLibrary
import reikai.domain.source.SourceKey
import reikai.domain.track.EntryTrackPorts
import reikai.domain.track.RemoteFirstRemoval
import reikai.domain.track.TrackedChapterNumber
import reikai.domain.track.autobind.AutoBindTrackers
import reikai.domain.track.autobind.TrackingButtonState
import reikai.domain.track.autobind.offerTrackers
import reikai.domain.track.autobind.trackingButtonState
import reikai.presentation.browse.AddOutcome
import reikai.presentation.browse.DuplicatePrompt
import reikai.presentation.browse.MangaLibraryAdder
import reikai.presentation.browse.addEntry
import reikai.presentation.browse.finishAdd
import reikai.presentation.details.AddToLibraryOffer
import reikai.presentation.details.ClearDownloadsTarget
import reikai.presentation.details.EntryAutoTrackOnMarkRead
import reikai.presentation.details.EntryChapterListItem
import reikai.presentation.details.EntryEditInfoUi
import reikai.presentation.details.EntryManageSourceInfo
import reikai.presentation.details.EntryMergeActionHost
import reikai.presentation.details.EntryMergeGroupHost
import reikai.presentation.details.EntryMergeSource
import reikai.presentation.details.EntryWebPage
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
import reikai.presentation.details.resolveHiddenChapterView
import reikai.presentation.details.saveScanlatorFilter
import reikai.presentation.details.unifiedViewMember
import reikai.presentation.details.webPageIn
import reikai.presentation.library.sourceKeyQuery
import reikai.presentation.selection.EntrySelection
import reikai.presentation.selection.SelectionState
import reikai.presentation.translate.ChapterTranslationVerbs
import reikai.translate.TranslationActions
import reikai.translate.page.MangaPagesExportWorker
import reikai.translate.page.toPicked
import reikai.util.endsCaller
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.preference.TriState
import tachiyomi.core.common.preference.getAndSet
import tachiyomi.core.common.util.lang.SubscriberGate
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.pausedWhileUnsubscribed
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.interactor.SetMangaDefaultChapterFlags
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetCustomMangaInfo
import tachiyomi.domain.manga.interactor.GetFlatMetadataById
import tachiyomi.domain.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.interactor.SetCustomMangaInfo
import tachiyomi.domain.manga.interactor.SetMangaChapterFlags
import tachiyomi.domain.manga.model.CustomMangaInfo
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaWithChapterCount
import tachiyomi.domain.manga.model.asMangaCover
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.track.model.Track
import tachiyomi.i18n.MR
import tachiyomi.source.local.isLocal
import java.util.Collections
import kotlin.math.floor
import kotlin.time.Duration.Companion.seconds

// RK: max related candidates shown in the details carousel; the full pool is kept in the cache for
// the "See all" browse grid.
private const val CAROUSEL_CAP = 30

@AssistedInject
class MangaViewModel(
    private val context: Context,
    @Assisted private val mangaId: Long,
    @Assisted private val isFromSource: Boolean,
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val basePreferences: BasePreferences,
    private val sourcePreferences: SourcePreferences,
    private val libraryPreferences: LibraryPreferences,
    trackPreferences: TrackPreferences,
    readerPreferences: ReaderPreferences,
    private val trackerManager: TrackerManager,
    private val trackChapter: TrackChapter,
    private val trackedChapterNumber: TrackedChapterNumber, // RK: the number a merged series' push sends
    private val refreshTracks: RefreshTracks, // RK: upstream lists this last
    private val downloadManager: DownloadManager,
    private val downloadCache: DownloadCache,
    private val getMangaAndChapters: GetMangaWithChapters,
    // RK: getDuplicateLibraryManga moved to MangaLibraryAdder.findDuplicates, which toggleFavorite asks
    private val getAvailableScanlators: GetAvailableScanlators,
    private val getExcludedScanlators: GetExcludedScanlators,
    private val setExcludedScanlators: SetExcludedScanlators,
    private val setMangaChapterFlags: SetMangaChapterFlags,
    private val setMangaDefaultChapterFlags: SetMangaDefaultChapterFlags,
    private val setReadStatus: SetReadStatus,
    private val updateChapter: UpdateChapter,
    private val updateManga: UpdateManga,
    // RK: coverCache moved out, the heart's covers to RemoveMangaFromLibrary and Reset all's to ResetEntryInfo
    private val resetEntryInfo: ResetEntryInfo,
    // RK --> a tracker bound on one source of a merged series counts for the whole group, so every read
    // here goes through GetTracksInGroup instead of Mihon's per-manga GetTracks.
    private val getTracksInGroup: GetTracksInGroup,
    // RK <--
    private val filterChaptersForDownload: FilterChaptersForDownload,
    private val updateMangaFromRemote: UpdateMangaFromRemote,
    // RK -->
    private val mergeManager: MangaMergeManager,
    private val mangaLibraryAdder: MangaLibraryAdder,
    private val removeMangaFromLibrary: RemoveMangaFromLibrary,
    private val combineLocalVolumes: CombineLocalVolumes,
    private val mergedChapterProvider: MergedChapterProvider,
    private val newChapterDownloads: NewChapterDownloads,
    private val mangaPreferences: MangaPreferences,
    private val relatedMangasLoader: RelatedMangasLoader,
    private val recommendationPreferences: ReikaiRecommendationPreferences,
    private val relatedMangaCache: RelatedMangaCache,
    private val relatedLibraryKeys: RelatedLibraryKeys,
    private val refreshTrackerLibrary: RefreshTrackerLibrary,
    private val prepareRecommendationAssembly: PrepareRecommendationAssembly,
    private val networkToLocalManga: NetworkToLocalManga,
    private val uiPreferences: UiPreferences,
    private val getFlatMetadataById: GetFlatMetadataById,
    private val getPagePreviews: GetPagePreviews,
    // RK: manga custom-info overlay. getCustomMangaInfo drives the non-destructive display overlay;
    // setCustomMangaInfo persists edits from the shared edit-info dialog.
    private val getCustomMangaInfo: GetCustomMangaInfo,
    private val setCustomMangaInfo: SetCustomMangaInfo,
    private val sourceManager: SourceManager,
    private val exhPreferences: ExhPreferences,
    private val updateHelper: EHentaiUpdateHelper,
    private val trackPorts: EntryTrackPorts,
    private val autoBindTrackers: AutoBindTrackers,
    private val remoteFirstRemoval: RemoteFirstRemoval,
    private val editChapterNumber: EditChapterNumber,
    private val chapterSettings: MangaChapterSettings,
    private val sourceContacts: SourceContacts,
    private val localSeriesRelink: LocalSeriesRelink,
    private val translationActions: TranslationActions,
    // RK <--
) : ViewModel() {

    private val subscriberGate = SubscriberGate()

    val snackbarHostState = SnackbarHostState() // RK: moved up, addToLibraryOffer shows on it
    private val addToLibraryOffer = AddToLibraryOffer(snackbarHostState, context) // RK

    // RK: a gallery id to open in this screen's place, see observeExhRootRedirect
    private val exhRootRedirect = Channel<Long>(Channel.CONFLATED)
    val exhRootRedirects: Flow<Long> = exhRootRedirect.receiveAsFlow()

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(mangaId: Long, isFromSource: Boolean): MangaViewModel
    }

    // RK: snackbarHostState moved above state
    private val successState: State.Success?
        get() = state.value as? State.Success

    val manga: Manga?
        get() = successState?.manga

    val source: Source?
        get() = successState?.source

    private val isFavorited: Boolean
        get() = manga?.favorite ?: false

    private val allChapters: List<ChapterList.Item>?
        get() = successState?.chapters

    private val filteredChapters: List<ChapterList.Item>?
        get() = successState?.processedChapters

    // RK: the crossed preference names resolve in the one kernel every chapter list reads.
    val chapterSwipeStartAction = libraryPreferences.chapterSwipeActions().start
    val chapterSwipeEndAction = libraryPreferences.chapterSwipeActions().end

    // RK: autoTrackState moved to EntryAutoTrackOnMarkRead, which reads the preference itself.

    private val skipFiltered by readerPreferences.skipFiltered.asState(viewModelScope)

    val isUpdateIntervalEnabled =
        LibraryPreferences.MANGA_OUTSIDE_RELEASE_PERIOD in libraryPreferences.autoUpdateMangaRestrictions.get()

    // RK --> every holder sits above the seed and the state: the seed starts running, and the state captures
    // them, while the constructor is still running, and a holder declared below would still be null then.

    // Chapter multi-select, shared with novels through the kernel. It replaces upstream's first/last
    // index window, which could disagree with the selection it described. The state shows it retained
    // to the visible rows; the verbs retain it before they write.
    private val chapterSelection = MutableStateFlow(SelectionState<Long>())

    // Shared merge read/observe wiring: the group ids (just this manga when ungrouped), the selected
    // source chip, the membership observer, and the switcher chips. Written once in EntryMergeGroupHost so a
    // manga/novel drift like the old missing-refresh bug can't recur; the novel model composes the same host.
    // Manga's anchor is constant, so anchorChanges is mangaId alone and the host re-resolves on group
    // changes; source resolution is the synchronous getOrStub in buildMergeSources.
    private val mergeGroup = EntryMergeGroupHost(
        mergeManager = mergeManager,
        initialIds = longArrayOf(mangaId),
        anchorChanges = flowOf(mangaId),
        onSourceChange = { from, to -> chapterSelection.update { EntrySelection.afterChipFlip(it, from, to) } },
        resolveSources = { ids -> buildMergeSources(ids) },
    )

    // Hide/unhide chapters (twin of the novel mechanism, pinned by resolveHiddenChapterView; full list at
    // applyHiddenChapters). The pref is the persisted/backed-up set of hidden chapter keys; showHiddenFlow
    // is the transient "temporarily reveal hidden chapters" toggle.
    private val hiddenChaptersPref = mangaPreferences.hiddenChapters()
    private val dismissedWarningsPref = mangaPreferences.dismissedSourceWarnings() // RK
    private val numberHintMemo = ChapterNumberHint.Memo<Chapter>()
    private val showHiddenFlow = MutableStateFlow(false)

    // The page-preview subscription the seed starts, replaced when a refresh loads the previews again.
    private var pagePreviewsJob: Job? = null
    // RK <--

    private val dialog = MutableStateFlow<Dialog?>(null)

    private val isRefreshingData = MutableStateFlow(false)

    // RK --> the stored rows are read again as each fetch ends, so the page shows as refreshing until its list holds
    // what was fetched: the database flow alone would bring the rows some time after the flag fell
    private val reads = MutableStateFlow(0)

    private fun endRefresh() {
        reads.update { it + 1 }
        isRefreshingData.value = false
    }
    // RK <--

    private val downloadStates = MutableStateFlow(emptyMap<Long, Download.State>())

    // Progress ticks often, so only the download indicators that read it recompose instead of every tick rebuilding
    // the chapter list
    private val downloadProgress = mutableStateMapOf<Long, Int>()

    // A finished chapter leaves the queue, and its last status change can be lost with it, so its state is left to
    // the queried item once it's no longer queued
    private val queuedDownloadStates = combine(downloadStates, downloadManager.queueState) { states, queue ->
        val queuedChapterIds = queue.mapTo(HashSet()) { it.chapter.id }
        states.filterKeys { it in queuedChapterIds }
    }

    private val hideMissingChapters = libraryPreferences.hideMissingChapters.get()

    // RK: what the page loads on its own rather than reads from the database: the cover tint, the page
    // previews and the related carousel. previewsRowCount is read once, as before.
    private val extras = MutableStateFlow(Extras(previewsRowCount = uiPreferences.previewsRowCount.get()))

    // RK --> upstream's defaultChapterFlagsJob, which also seeds what the first state must already show: the
    // merge group (so a merged series never shows its own source's list first), the refresh flag (which the
    // related carousel waits on) and the page-preview spinner. Every input of the state waits for it.
    // Null when the id has no row (a deleted entry, a stale notification), which opens the shared not-found
    // page, as a novel's missing row does; any other failed read takes the screen down, as upstream's does.
    // awaitAsOne reports an empty result as a NullPointerException, SQLDelight's own contract.
    private val seed = viewModelScope.async(Dispatchers.IO) {
        val manga = try {
            getMangaAndChapters.awaitManga(mangaId)
        } catch (_: NullPointerException) {
            return@async null
        }
        // So an entry outside the library isn't shown with its old chapter settings first
        if (!manga.favorite) {
            setMangaDefaultChapterFlags.await(manga)
        }
        mergeGroup.refresh(mangaId)
        val needRefreshInfo = !manga.initialized
        // RK: a filter hiding every chapter does not make this a first fetch.
        val needRefreshChapter = getMangaAndChapters.awaitChapters(mangaId).isEmpty()
        isRefreshingData.value = needRefreshInfo || needRefreshChapter
        val source = sourceManager.getOrStub(manga.source)
        if (source.getMainSource<PagePreviewSource>() != null) {
            extras.update { it.copy(pagePreviewsState = PagePreviewState.Loading) }
            getPagePreviews(manga, source)
        }
        FirstFetch(details = needRefreshInfo, chapters = needRefreshChapter)
    }

    /** [flow] once [seed] has run, so no input reads the unseeded group or flags; nothing for a missing row. */
    private fun <T> seeded(flow: Flow<T>): Flow<T> = flow {
        if (seed.await() != null) emitAll(flow)
    }

    // When the manga is part of a merge group, the chapter list is the aggregated union of every grouped
    // source; otherwise it stays the single-source list.
    private val chapterView = seeded(
        combine(
            reads.flatMapLatest { read ->
                listedChapters(mangaId).map { read to it }
            }
                .distinctUntilChanged(),
            mergeGroup.state,
        ) { (read, mangaAndChapters), group ->
            ChapterInputs(mangaAndChapters, group, read)
        },
    )
        // A download, the queue or a hide only re-renders the loaded rows, as upstream's combine does.
        .loadThenRenderOn(
            merge(
                downloadCache.changes.pausedWhileUnsubscribed(),
                downloadManager.queueState.pausedWhileUnsubscribed(),
                hiddenChaptersPref.changes(),
                dismissedWarningsPref.changes(), // RK
                showHiddenFlow,
                basePreferences.downloadedOnly.changes(), // RK: the filter and Resume read it per render
            ),
        ) { (own, group, read) ->
            val manga = own.manga
            val ownChapters = own.visible
            val selectedSource = group.selected
            // Each list carries the group it was built for, so the chips drawn over it are that group's.
            when {
                selectedSource != null && group.ids.size > 1 ->
                    singleSourceChaptersFlow(manga, selectedSource, group)
                group.ids.size <= 1 ->
                    flowOf(
                        MergedChapters(
                            manga = manga,
                            chapters = ownChapters,
                            evidence = own.stored,
                            gapPresent = own.stored.gapPresent(),
                            mangaBySource = emptyMap(),
                            flags = { ownFlags(ownChapters, manga) },
                        ),
                    )
                else ->
                    mergedChaptersFlow(manga, group)
            }.map { Triple(it, group, read) }
        }
        .map { (mc, group, read) ->
            val flags = mc.flags()
            val items = mc.chapters.toChapterListItems(mc.manga, flags, mc.mangaBySource, mc.downloadTargets)
            val downloadedOnly = basePreferences.downloadedOnly.get()
            val isHidden = mc.hiddenIn(hiddenChaptersPref.get())
            ChapterView(
                merged = mc,
                source = sourceManager.getOrStub(mc.manga.source),
                hidden = applyHiddenChapters(items, mc, downloadedOnly, isHidden),
                downloadedOnly = downloadedOnly,
                numberHints = mc.copies.numberHints(isHidden),
                downloadFolderOwner = downloadFolderOwnerOf(
                    mc.displayManga,
                    mc.mangaBySource.values.ifEmpty { listOf(mc.manga) },
                ),
                group = group,
                copiesElsewhere = flags.copiesElsewhere(mc.downloadTargets),
                read = read,
                mismatchedSource = mc.mismatchedSource?.takeIf { it.warningKey() !in dismissedWarningsPref.get() },
            )
        }

    // The filter covers the sources on screen: the chip's, or every source of a merged series under All,
    // whose unified list shows all their chapters (see GroupState.viewedIds).
    private val scanlators = seeded(mergeGroup.state)
        .flatMapLatest { group ->
            observeScanlatorFilter(
                group.viewedIds(mangaId),
                getAvailableScanlators::subscribe,
                getExcludedScanlators::subscribe,
            ).map { it.view }
        }
        .distinctUntilChanged()

    // The active source's gallery metadata (primary when unified), so the tag chips and info box follow a
    // source-chip switch, the first open's fetch storing it, and a gallery update rewriting it.
    private val galleryMetadata = mergeGroup.selectedSourceChanges
        .flatMapLatest { selected ->
            val targetId = selected ?: mangaId
            getFlatMetadataById.subscribe(targetId).map { flat -> raiseMetadata(flat, targetId) }
        }

    private val mergeInputs = combine(
        scanlators,
        // The overlay is applied at the display layer via Manga.withCustomInfo; the raw manga stays
        // source-accurate.
        getCustomMangaInfo.subscribe(mangaId).distinctUntilChanged(),
        // Only to render again once the chips resolve: the state reads them for the list's own group.
        mergeGroup.chips,
        galleryMetadata,
        // The chip's own row, for its cover address alone (shownManga).
        mergeGroup.selectedSourceChanges.flatMapLatest { id -> id?.let(getCustomMangaInfo::subscribe) ?: flowOf(null) },
    ) { scanlators, customInfo, _, galleryMetadata, chipCustomInfo ->
        MergeInputs(scanlators, customInfo, galleryMetadata, chipCustomInfo)
    }

    // Counted by the tracking sheet's own offer rule, the one the novel details screen runs too; the
    // port's read spans the merge group.
    private val trackers = flow { emit(trackPorts.of(EntryId.Manga(mangaId))) }
        .flatMapLatest { port ->
            combine(
                port.tracks().catch { logcat(LogPriority.ERROR, it) },
                trackerManager.loggedInTrackersFlow(),
            ) { mangaTracks, loggedInTrackers ->
                val offered = offerTrackers(port, loggedInTrackers, autoBindTrackers).offered
                trackingButtonState(mangaTracks.map { it.trackerId }, offered)
            }
        }
        .distinctUntilChanged()
        .onStart { emit(TrackingButtonState(count = 0, hasTrackers = false)) }

    // The shown member's web page, asked of the extension only when that member changes. The extension
    // answers without suspending, so the page is in hand on the pass that first shows the member.
    private val shownWebPage = ShownWebPage<Pair<Manga, Source>>(viewModelScope) { (manga, source) ->
        manga.webPageIn(source)
    }
    // RK <--

    val state: StateFlow<State> = combine(
        chapterView,
        mergeInputs, // RK
        trackers,
        combine(chapterSelection, queuedDownloadStates.pausedWhileUnsubscribed(), ::Pair),
        combine(dialog, isRefreshingData, extras, ::Triple), // RK: extras
    ) {
            view,
            merge,
            tracking,
            (selection, downloads),
            (dialog, isRefreshingData, extras),
        ->
        val mc = view.merged
        // RK --> a rebuilt list drops selected rows its filters no longer show, as novels do
        val withDownloads = view.hidden.chapters.map { item ->
            // A row whose download fetches another source's copy follows that copy through the queue.
            val download = mc.downloadTargets.queuedFor(item.id, downloads::get) ?: return@map item
            item.copy(downloadState = download)
        }
        val selectedIds = if (selection.isEmpty) {
            emptySet()
        } else {
            EntrySelection.retain(
                selection,
                withDownloads.applyFilters(mc.manga, view.downloadedOnly).map {
                    it.id
                }.toList(),
            ).selection
        }
        // RK <--
        State.Success(
            manga = mc.manga,
            source = view.source,
            isFromSource = isFromSource,
            chapters = if (selectedIds.isEmpty()) {
                withDownloads
            } else {
                withDownloads.map { it.copy(selected = it.id in selectedIds) }
            },
            // RK -->
            mergedMangaById = mc.mangaBySource,
            mergeSources = mergeGroup.chipsOf(view.group),
            selectedSourceMangaId = view.group.selected,
            mergeDisplayManga = mc.displayManga,
            mergeDisplaySource = mc.displaySource,
            mergeServedManga = mc.servedManga,
            mergeServedSource = mc.servedSource,
            downloadTargets = mc.downloadTargets,
            copiesElsewhere = view.copiesElsewhere,
            mismatchedSource = view.mismatchedSource,
            downloadFolderOwner = view.downloadFolderOwner,
            galleryMetadata = merge.galleryMetadata,
            relatedItems = extras.relatedItems,
            relatedTotalCount = extras.relatedTotalCount,
            relatedLoading = extras.relatedLoading,
            // RK <--
            availableScanlators = merge.scanlators.available,
            excludedScanlators = merge.scanlators.excluded,
            trackingCount = tracking.count,
            hasLoggedInTrackers = tracking.hasTrackers,
            isRefreshingData = isRefreshingData || view.read < reads.value, // RK
            dialog = dialog,
            hideMissingChapters = hideMissingChapters,
            // RK -->
            downloadedOnly = view.downloadedOnly,
            showHidden = view.hidden.showHidden,
            hasHiddenChapters = view.hidden.hasHiddenChapters,
            hiddenChapterIds = view.hidden.hiddenChapterIds,
            gapPresent = view.hidden.gapPresent,
            numberHints = view.numberHints,
            resumeChapter = view.hidden.resumeChapter,
            storedChapters = view.hidden.storedChapters,
            duplicateEvidence = mc.evidence,
            customInfo = merge.customInfo,
            chipCustomInfo = merge.chipCustomInfo,
            seedColor = extras.seedColor,
            pagePreviewsState = extras.pagePreviewsState,
            previewsRowCount = extras.previewsRowCount,
            webPage = shownWebPage.of(
                (mc.displayManga ?: mc.servedManga ?: mc.manga) to (mc.displaySource ?: mc.servedSource ?: view.source),
            ),
            // RK <--
        )
    }
        // Composition would otherwise build these on first read, on the main thread, for every new state
        .onEach {
            val _ = it.processedChapters
            val _ = it.chapterListItems
            val _ = it.missingChapterCount // RK
        }
        // RK: a missing row's seeded inputs never emit, so it says so in place of the list
        .let { loaded -> merge<State>(loaded, flow { if (seed.await() == null) emit(State.NotFound) }) }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope + subscriberGate, subscriberGate.whileSubscribed(5.seconds), State.Loading)

    // RK --> cover-based theming
    val themeCoverBased = uiPreferences.themeCoverBased.get()

    // RK: recommendations are enabled but placed in the three-dot menu, so the screen shows a
    // "Recommendations" overflow action instead of the inline carousel. Read once, like themeCoverBased.
    val recommendationsInMenu = recommendationPreferences.enableRelatedMangas.get() &&
        recommendationPreferences.relatedPlacement.get() == RelatedPlacement.MENU

    /** Seed the details theme from the cover, through the kernel novels use too (mirrors Komikku setPaletteColor). */
    fun updateSeedColor() {
        // Computed regardless of the themeCoverBased pref: the page only applies it when the pref is on
        // (MangaScreen), but the shared edit-info dialog always tints from the cover, so the seed must be
        // available either way.
        val manga = manga ?: return
        viewModelScope.launchIO {
            val cover = manga.asMangaCover()
            val color = EntryId.Manga(manga.id).seedColor(cover.url, cover.lastModified, manga.favorite) {
                context.extractCoverColor(cover)
            } ?: return@launchIO
            extras.update { it.copy(seedColor = Color(color)) }
        }
    }
    // RK <--

    init {
        viewModelScope.launch(Dispatchers.Default) {
            // RK: a merged series lists every grouped source's chapters, so their downloads are followed too
            downloadManager.statusFlow()
                .filter { it.manga.id in mergeGroup.relatedIds }
                .catch { logcat(LogPriority.ERROR, it) }
                .collect(::updateDownloadState)
        }
        viewModelScope.launch(Dispatchers.Default) {
            downloadManager.progressFlow()
                .filter { it.manga.id in mergeGroup.relatedIds } // RK
                .catch { logcat(LogPriority.ERROR, it) }
                .collect { downloadProgress[it.chapter.id] = it.progress }
        }

        // RK --> the host's membership observer stays eager: the merge verbs read its group synchronously.
        mergeGroup.observe(viewModelScope)
        observeExhRootRedirect()
        // RK <--

        viewModelScope.launch {
            // RK: decided by the seed, before the first state, rather than from the loaded state as upstream
            // does, so the refresh flag the first frame shows is already the right one
            val fetch = seed.await() ?: return@launch
            // Fetch info-chapters when needed
            if (fetch.details || fetch.chapters) {
                fetchAllFromSource(
                    manga = getMangaAndChapters.awaitManga(mangaId),
                    manualFetch = false,
                    fetchDetails = fetch.details,
                    fetchChapters = fetch.chapters,
                )
                endRefresh() // RK
            }
        }
    }

    // RK --> load the first page of gallery page previews for sources that support it, and again when expired
    // links drop the cached list. Synchronized because the seed starts it on IO and a refresh restarts it.
    @Synchronized
    private fun getPagePreviews(manga: Manga, source: Source) {
        pagePreviewsJob?.cancel()
        pagePreviewsJob = viewModelScope.launchIO {
            getPagePreviews.subscribe(manga, source, 1).collect { result ->
                val previews = when (result) {
                    is GetPagePreviews.Result.Error -> PagePreviewState.Error(result.error)
                    is GetPagePreviews.Result.Success -> PagePreviewState.Success(result.pagePreviews)
                    GetPagePreviews.Result.Unused -> PagePreviewState.Unused
                }
                extras.update { it.copy(pagePreviewsState = previews) }
            }
        }
    }
    // RK <--

    fun fetchAllFromSource(manualFetch: Boolean = true) {
        viewModelScope.launch {
            isRefreshingData.value = true
            fetchAllFromSource(
                manga = getMangaAndChapters.awaitManga(mangaId),
                manualFetch = manualFetch,
                fetchDetails = true,
                fetchChapters = true,
            )
            endRefresh() // RK
            // RK --> previews too, after the chapter fetch whose ids key the cached list
            val manga = getMangaAndChapters.awaitManga(mangaId)
            getPagePreviews(manga, sourceManager.getOrStub(manga.source))
            // RK <--
        }
    }

    private suspend fun fetchAllFromSource(
        manga: Manga,
        manualFetch: Boolean,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ) {
        // RK: refresh every source in a merged group, not just the primary. A source merged in via
        //     long-press "add from another source" never fetched at add time, so without this its
        //     chip stays stale on refresh; each member goes through its own source's fetch (the same
        //     path Browse uses), populating details, chapters and gallery metadata. Just the primary
        //     when not merged, so non-grouped entries behave exactly as before.
        val groupIds = mergeGroup.relatedIds
        try {
            // RK --> one fetch per grouped source by the rule novels share; the first failure is rethrown
            // once all have run
            val newChapters = Collections.synchronizedList(mutableListOf<Chapter>())

            // Recorded as a contact, so a new chapter queued below still waits out the source's delay
            suspend fun fetch(source: Source, manga: Manga) = sourceContacts.reaching(SourceKey.Manga(source.id)) {
                updateMangaFromRemote(
                    source = source,
                    manga = manga,
                    fetchDetails = fetchDetails,
                    fetchChapters = fetchChapters,
                    manualFetch = manualFetch,
                )
            }.onSuccess { newChapters += it.newChapters }
            val firstError = try {
                refreshMergeGroup(
                    anchor = { fetch(sourceManager.getOrStub(manga.source), manga) },
                    siblings = groupIds.filter { it != manga.id }.map { getMangaAndChapters.awaitManga(it) },
                    sourceOf = { sourceManager.get(it.source) },
                    refresh = { manga, source -> fetch(source, manga) },
                )
            } finally {
                // Also when the page closes while a slow source loads: what the others stored is never new again.
                if (manualFetch) downloadNewChapters(newChapters.toList())
            }
            firstError?.let { throw it }
            // RK <--
        } catch (e: Exception) {
            // RK --> a cancelled refresh says nothing
            if (e.endsCaller()) return
            // a local series whose folder is gone may have been renamed outside the app, so the
            // folders holding its files are offered in place of the failure; a failure of that question
            // itself must not throw out of this handler, so it falls back to the message
            val candidates = localSeriesRelink.offerAfterFailure(StoredType.MANGA, manga.id, manga.isLocal())
            if (candidates != null) {
                dialog.value = Dialog.RelinkSeries(manga.title, candidates)
                return
            }
            // RK <--
            // RK: the wording is shared with the novel details refresh
            val message = with(context) { e.refreshFailureMessage() }

            viewModelScope.launch {
                snackbarHostState.showSnackbar(message = message)
            }
        }
    }

    // RK --> links the series to the folder the user picked, on the app scope so a closed page does not cut the
    // write off, then refreshes it there as a pull to refresh does, which reads the row the link wrote
    fun relinkSeries(folder: String) {
        val manga = successState?.manga ?: return
        appScope.launch {
            localSeriesRelink.relinkThenRefresh(
                StoredType.MANGA,
                manga.id,
                folder,
                refresh = { fetchAllFromSource() },
                failed = {
                    viewModelScope.launchIO {
                        snackbarHostState.showSnackbar(context.stringResource(MR.strings.local_series_link_failed))
                    }
                },
            )
        }
    }
    // RK <--

    // Manga info - start

    fun toggleFavorite() {
        toggleFavorite(checkDuplicate = true) // RK: a remove reports itself, see removeFromLibrary
    }

    // RK --> the heart's confirmed remove. Which entries leave is the details removal rule novels share
    //        (DetailsRemoval); the downloads prompt sees exactly those.
    fun removeFromLibrary(mangaIds: List<Long>) {
        // On the app scope from the confirm on, the re-check included: the removal is several writes, and a page
        // closed before or between them leaves the entry in the library or a member half removed. Only the
        // downloads prompt needs the page.
        appScope.launchIO {
            // A confirm left open while the entry left the library elsewhere does nothing.
            val targets = mangaIds.map { getMangaAndChapters.awaitManga(it) }.filter { it.favorite }
            if (targets.isEmpty()) return@launchIO
            removeNow(targets)
        }
    }

    private suspend fun removeNow(targets: List<Manga>) {
        promptDeleteDownloadsOnRemoved(removeMangaFromLibrary.await(targets.map { it.id }))
    }

    // On the page's own scope: the account removal reaches here on an app-wide one.
    private fun promptDeleteDownloadsOnRemoved(removedIds: List<Long>) {
        viewModelScope.launchIO {
            snackbarHostState.offerToDeleteDownloads(
                context = context,
                removed = removedIds.map { getMangaAndChapters.awaitManga(it) },
                deleteScope = appScope,
                hasDownloads = { downloadManager.getDownloadCount(it) > 0 },
            ) { downloadManager.deleteManga(it, sourceManager.getOrStub(it.source)) }
        }
    }
    // RK <--

    /**
     * Update favorite status of manga, (removes / adds) manga (to / from) library.
     */
    fun toggleFavorite(
        // RK: onRemoved dropped, the remove reporting the entries it actually took out instead
        checkDuplicate: Boolean,
    ) {
        val state = successState ?: return
        viewModelScope.launchIO {
            val manga = state.manga

            if (isFavorited) {
                // Remove from library
                // RK --> always asks, once: the shared confirm (a merged entry's All view offering the group,
                //        a source chip taking its own entry), or an E-Hentai gallery's account confirm
                dialog.value = when (val prompt = mergeGroup.removal(manga.id).prompt(::hasOwnRemoveConfirm)) {
                    is RemovalPrompt.Confirm -> Dialog.RemoveFromLibrary(prompt.removal)
                    is RemovalPrompt.SourceConfirm -> Dialog.EhRemoveFavorite(
                        getMangaAndChapters.awaitManga(prompt.entryId),
                    )
                }
                // RK <--
            } else {
                // Add to library
                // First, check if duplicate exists if callback is provided
                if (checkDuplicate) {
                    // RK --> the merge-aware duplicate prompt every add path takes from the shared adder
                    val prompt = mangaLibraryAdder.findDuplicates(manga)

                    if (prompt != null) {
                        dialog.value = Dialog.DuplicateManga(manga, prompt)
                        return@launchIO
                    }
                    // RK <--
                }

                // RK: the shared add sequence, so no add path can drift from the others: decide,
                // favorite, file, and abandon the whole add if the favorite write fails.
                val outcome = addEntry(
                    resolveCategories = { mangaLibraryAdder.landingCategories(manga.id) },
                    favorite = { mangaLibraryAdder.favoriteForAdd(manga.id) },
                    fileCategories = { _, categoryIds -> mangaLibraryAdder.moveToCategories(manga, categoryIds) },
                )
                // RK: the favorite step binds the trackers and, through the source-tracker hook, backs an
                //     E-Hentai gallery up to the account, so a picker's dismiss binds and pushes nothing.
                if (outcome == AddOutcome.NeedsCategoryChoice) showChangeCategoryDialog()
            }
        }
    }

    // RK: add-time grouping, through the shared add sequence, filed in the group's categories so it
    // never asks. Only the picks the user chose: the duplicate list is fuzzy, so merging every match
    // would fuse distinct series.
    fun addToExistingGroup(selectedIds: List<Long>) {
        val manga = successState?.manga ?: return
        appScope.launch {
            val _ = addEntry(
                resolveCategories = { mangaLibraryAdder.groupCategoryIdsOf(selectedIds) },
                favorite = { mangaLibraryAdder.joinGroup(manga, selectedIds) },
                fileCategories = { _, categoryIds -> mangaLibraryAdder.moveToCategories(manga, categoryIds) },
            )
        }
    }

    // RK -->

    // Komikku's root redirect: opening a gallery whose version chain holds an older favorited copy
    // reconciles the chain and opens that copy. Sequential, so a reconcile is never cut off halfway.
    private fun observeExhRootRedirect() {
        if (!DebugToggles.ENABLE_EXH_ROOT_REDIRECT.enabled) return
        viewModelScope.launchIO {
            // Only a gallery has a version chain; watching any other entry would hold its chapter query open for the
            // model's whole life. A missing row has nothing to redirect.
            seed.await() ?: return@launchIO
            if (!getMangaAndChapters.awaitManga(mangaId).isEhBasedManga()) return@launchIO
            val root = getMangaAndChapters.subscribe(mangaId, applyScanlatorFilter = true)
                .distinctUntilChanged()
                .mapNotNull { (manga, chapters) -> favoritedRootOf(manga, chapters) }
                .first()
            exhRootRedirect.send(root)
        }
    }

    private suspend fun favoritedRootOf(manga: Manga, chapters: List<Chapter>): Long? {
        if (chapters.isEmpty() || !manga.isEhBasedManga()) return null
        val accepted = runCatchingCancellable {
            updateHelper.findAcceptedRootAndDiscardOthers(manga.source, chapters)?.first
        }
            .onFailure { logcat(LogPriority.ERROR, it) { "Error loading accepted chapter chain" } }
            .getOrNull() ?: return null
        return accepted.manga.id.takeIf { it != manga.id && accepted.manga.favorite }
    }

    // The account confirm is per gallery, so only a remove of one gallery asks it.
    private suspend fun hasOwnRemoveConfirm(mangaId: Long): Boolean {
        return getMangaAndChapters.awaitManga(mangaId).isEhBasedManga() && exhPreferences.isFavoritesBackupOn()
    }

    // A failed account removal keeps the gallery in the library. The removal runs on an app-wide scope
    // so leaving the page mid-request cannot drop the library half; the downloads prompt needs the page.
    fun confirmEhRemoveFromLibrary(gallery: Manga, removeFromAccount: Boolean) {
        dismissDialog()
        viewModelScope.launchIO {
            if (!getMangaAndChapters.awaitManga(gallery.id).favorite) return@launchIO
            val source = sourceManager.get(gallery.source) as? EHentai ?: return@launchIO removeNow(listOf(gallery))
            source.removeGallery(remoteFirstRemoval, gallery, removeFromAccount) { removeNow(listOf(gallery)) }
        }
    }
    // RK <--

    fun showChangeCategoryDialog() {
        val manga = successState?.manga ?: return
        viewModelScope.launch {
            // RK: the adder's picker, ordered by the category sort-order pref like the library's pickers.
            val selection = mangaLibraryAdder.categoryPickerSelection(manga.id)
            dialog.value = Dialog.ChangeCategory(
                manga = manga,
                initialSelection = selection,
            )
        }
    }

    fun showSetFetchIntervalDialog() {
        val manga = successState?.intervalManga ?: return // RK: the All view's served member
        dialog.value = Dialog.SetFetchInterval(manga)
    }

    fun setFetchInterval(manga: Manga, interval: Int) {
        // RK: outlives a details screen closed right after the dialog
        appScope.launch {
            updateManga.awaitUpdateFetchInterval(
                // Custom intervals are negative
                manga.copy(fetchInterval = -interval),
            )
        }
    }

    // RK: hasDownloads / deleteDownloads moved into promptDeleteDownloadsOnRemoved, over the entries removed

    // RK --> The chapter the anchor's page previews are pages of, which a preview tap opens.
    suspend fun pagePreviewChapter(): Chapter? = withIOContext {
        previewChapterOf(mangaId) { getMangaAndChapters.awaitChapters(it) }
    }
    // RK <--

    // RK --> The download directory the details overflow's Open folder opens.
    suspend fun viewedDownloadDir(): UniFile? {
        val owner = successState?.downloadFolderOwner ?: return null
        return downloadManager.findMangaDir(owner, sourceManager.getOrStub(owner.source))
    }

    // Counted off the download cache, which is in memory, so running it on every emission is cheap.
    private fun downloadFolderOwnerOf(viewed: Manga?, group: Collection<Manga>): Manga? =
        downloadFolderOwner(viewed, group.toList(), { it.id == mangaId }, { downloadManager.getDownloadCount(it) > 0 })
    // RK <--

    // RK --> Clear downloads for what the screen shows (EntryMergeGroupHost.clearDownloadsTarget).
    //        Distinct from promptDeleteDownloadsOnRemoved, which covers the entries a remove took out.
    fun showClearDownloadsDialog() {
        dialog.value = Dialog.ClearDownloads(mergeGroup.clearDownloadsTarget(mangaId))
    }

    fun clearDownloads(mangaIds: List<Long>) {
        appScope.launch {
            mangaIds.map { getMangaAndChapters.awaitManga(it) }
                .forEach { downloadManager.deleteManga(it, sourceManager.getOrStub(it.source)) }
        }
    }
    // RK <--

    // RK: the picker's confirm owes both writes the add deferred, in the shared order, so backing out
    // of the picker adds nothing and a failed favorite leaves no categories behind.
    fun moveMangaToCategoriesAndAddToLibrary(manga: Manga, categories: List<Long>) {
        // RK: a picker's confirm the screen closing must not cut off
        appScope.launch {
            val _ = finishAdd(
                categoryIds = categories,
                favorite = { if (manga.favorite) manga.id else mangaLibraryAdder.favoriteForAdd(manga.id) },
                fileCategories = { _, categoryIds -> mangaLibraryAdder.moveToCategories(manga, categoryIds) },
            )
        }
    }

    // Manga info - end

    // Chapters list - start

    private fun updateDownloadState(download: Download) {
        val chapterId = download.chapter.id
        downloadStates.update {
            // Terminal states are derived by the queried item itself, so drop the override instead
            // of letting it outlive reality, e.g. showing a since deleted chapter as downloaded.
            if (download.status == Download.State.NOT_DOWNLOADED || download.status == Download.State.DOWNLOADED) {
                it - chapterId
            } else {
                it + (chapterId to download.status)
            }
        }
        if (download.status == Download.State.DOWNLOADING) {
            downloadProgress[chapterId] = download.progress
        } else {
            downloadProgress.remove(chapterId)
        }
    }

    // RK: a merged row whose download fetches another source's copy reads that copy's progress
    fun getDownloadProgress(chapterId: Long): Int {
        val targets = successState?.downloadTargets ?: DownloadTargets.OWN
        return targets.queuedFor(chapterId, downloadProgress::get) ?: 0
    }

    // RK --> merged groups: each row resolves its own source's manga and the group's cross-source state
    private fun List<Chapter>.toChapterListItems(
        manga: Manga,
        // RK: the view's read, bookmarked and on-disk answers, in the view's merge scope.
        flags: GroupChapterFlags<Chapter>,
        // RK: for merged groups, each chapter's own source-manga, so download status resolves
        // against the source it actually came from (key: mangaId). Empty for non-merged manga.
        mangaBySource: Map<Long, Manga> = emptyMap(),
        // RK: the copy each row's download fetches, whose queue state the row shows
        downloadTargets: DownloadTargets,
    ): List<ChapterList.Item> {
        val queuedDownloads = downloadManager.getQueuedDownloadsByChapterId()
        return map { chapter ->
            val owner = mangaBySource[chapter.mangaId] ?: manga
            val activeDownload = if (owner.isLocal()) {
                null
            } else {
                downloadTargets.queuedFor(chapter.id, queuedDownloads::get)
            }
            // The rule every Reikai row reads, novels' details list included.
            val downloadState = downloadStateOf(activeDownload?.status) { flags.isDownloaded(chapter) }
            // RK <--

            ChapterList.Item(
                chapter = chapter,
                downloadState = downloadState,
                isRead = flags.isRead(chapter), // RK
                isBookmarked = flags.isBookmarked(chapter), // RK
            )
        }
    }

    // RK -->

    /** Combine inputs for the chapter flow. */
    private data class ChapterInputs(
        val own: ListedChapters,
        val group: EntryMergeGroupHost.GroupState,
        val read: Int,
    )

    /** The chapter flow's rows, built and hidden, with what the list derives from them. */
    private data class ChapterView(
        val merged: MergedChapters,
        val source: Source,
        val hidden: HiddenChapters,
        val downloadedOnly: Boolean,
        val numberHints: Map<Long, ChapterNumberHint.Hint>,
        val downloadFolderOwner: Manga?,
        val group: EntryMergeGroupHost.GroupState,
        val copiesElsewhere: Map<Long, Chapter>,
        val read: Int,
        val mismatchedSource: Manga?,
    )

    private data class MergeInputs(
        val scanlators: ScanlatorFilterView,
        val customInfo: CustomMangaInfo?,
        val galleryMetadata: RaisedSearchMetadata?,
        val chipCustomInfo: CustomMangaInfo?,
    )

    private data class Extras(
        val seedColor: Color? = null,
        val pagePreviewsState: PagePreviewState = PagePreviewState.Unused,
        val previewsRowCount: Int,
        val relatedItems: List<RelatedMangaItem> = emptyList(),
        val relatedTotalCount: Int = 0,
        val relatedLoading: Boolean = false,
    )

    /** What the first open fetches, decided by the seed. */
    private data class FirstFetch(val details: Boolean, val chapters: Boolean)

    /** Display payload for the chapter flow: the screen manga, the (possibly merged) chapter list,
     *  and the per-source manga for merged groups (empty when not merged). */
    private data class MergedChapters(
        val manga: Manga,
        val chapters: List<Chapter>,
        val mangaBySource: Map<Long, Manga>,
        // RK: read, bookmarked and on disk as the view's merge scope answers them for [chapters]. Built per
        // render, since the flags cache their disk probe and a download tick re-renders without reloading.
        val flags: () -> GroupChapterFlags<Chapter>,
        // RK: the listed copies [chapters] stands for and how they join: every source's under All, else its own
        // rows. The number markers and the missing numbers are read off these, since a merged list is restamped
        // and a copy joined to another's row is no missing number.
        val copies: List<Chapter> = chapters,
        val evidence: List<Chapter>,
        val gapPresent: ChapterGap.Present,
        val stitch: List<ChapterUnit> = emptyList(),
        // RK: per-source metadata shown in the info box when a source chip is active (null = unified).
        // Kept separate from [manga] so favorite / tracking / chapter-flag actions stay on the primary.
        val displayManga: Manga? = null,
        val displaySource: Source? = null,
        // RK: the installed member the All view serves in place of an anchor whose source is gone
        // (unifiedViewMember), null otherwise. Downloads, the web page and the interval follow it.
        val servedManga: Manga? = null,
        val servedSource: Source? = null,
        // RK: the copy each row's download fetches; only the All view moves one off a missing source
        val downloadTargets: DownloadTargets = DownloadTargets.OWN,
        val mismatchedSource: Manga? = null,
    ) {
        fun hiddenIn(hidden: Set<String>): (Chapter) -> Boolean =
            hidden.hiddenRows(MergeScope.Group, copies, stitch) { mangaBySource[it.mangaId] ?: manga }
    }

    /** Chapters of a single grouped source (chip selection), keyed for download by its own manga.
     *  Subscribes to the whole group even though it only shows one source's chapters, so a chapter
     *  read on a sibling still reads as read here: "have I read this chapter" is a property of the
     *  story, not of the source's own row, and the All view would otherwise disagree with the chip. */
    private suspend fun singleSourceChaptersFlow(
        displayManga: Manga,
        sourceMangaId: Long,
        group: EntryMergeGroupHost.GroupState,
    ): Flow<MergedChapters> {
        val sourceManager = sourceManager
        return combineSiblings(group) { siblings ->
            val chaptersBySource = siblings.associate { (id, _, chapters) -> id to chapters }
            val selected = siblings.first { it.id == sourceMangaId }
            val sourceManga = selected.manga
            val ownChapters = chaptersBySource[sourceMangaId].orEmpty()
            val pooled = chaptersBySource.values.flatten()
            val mangaBySource = siblings.associate { (id, manga, _) -> id to manga }
            val stitch = mergedChapterProvider.stitchOf(sourceMangaId)
            MergedChapters(
                manga = displayManga.withGroupChapterFlags(siblings.map { it.manga }),
                evidence = selected.stored,
                gapPresent = selected.stored.gapPresent(),
                chapters = ownChapters,
                mangaBySource = mapOf(sourceManga.id to sourceManga),
                displayManga = sourceManga,
                displaySource = sourceManager.getOrStub(sourceManga.source),
                // The chip shows one source, but a chapter read on a sibling still reads as read.
                flags = {
                    group.rowFlags(pooled, ownChapters, stitch, { it.id }, { it.read }, { it.bookmark }) {
                        downloadedIdsOf(pooled, mangaBySource, sourceManga)
                    }
                },
            )
        }
    }

    /** Keep every stored number for gap markers without loading a second copy of the chapter list. */
    private data class ListedChapters(
        val id: Long,
        val manga: Manga,
        val visible: List<Chapter>,
        val stored: List<Chapter>,
    )

    private suspend fun listedChapters(id: Long) = combine(
        getMangaAndChapters.subscribe(id),
        getExcludedScanlators.subscribe(id),
    ) { (manga, stored), hidden ->
        val visible = if (hidden.isEmpty()) {
            stored
        } else {
            stored.filterNot { groupsExcluded(it.scanlators, it.match.language, hidden) }
        }
        ListedChapters(id, manga, visible, stored)
    }

    /** Every grouped source's manga and chapters, in group order. */
    private suspend fun combineSiblings(
        group: EntryMergeGroupHost.GroupState,
        transform: suspend (Array<ListedChapters>) -> MergedChapters,
    ): Flow<MergedChapters> {
        val perSibling = group.ids.map { id ->
            listedChapters(id).distinctUntilChanged()
        }
        return combine(perSibling, transform)
    }

    /** Resolved once per emission over every copy, since the same probe answers three questions here. */
    private fun downloadedIdsOf(
        chapters: List<Chapter>,
        mangaBySource: Map<Long, Manga>,
        fallback: Manga,
    ): Set<Long> = downloadManager.downloadedChapterIds(chapters) { mangaBySource[it.mangaId] ?: fallback }

    /** Expand [chapters] to every grouped source's copy of the same merged chapters, so read /
     *  bookmark applies across the whole group. No-op when not merged.
     *
     *  Reads the stored stitch rather than matching chapter numbers, which two sources of one series
     *  count differently: comparing them reached a chapter several along on the sibling source. */
    private suspend fun expandToGroup(chapters: List<Chapter>): List<Chapter> =
        mergeGroup.expandToGroup(chapters, { it.id }, { mergedChapterProvider.stitchOf(mangaId) }, ::groupChaptersIn)

    suspend fun copiesOf(chapters: List<Chapter>, duplicates: Map<Long, List<Long>>): List<Chapter> =
        mergeGroup.copiesOf(
            chapters,
            { it.id },
            { mergedChapterProvider.stitchOf(mangaId) },
            ::groupChaptersIn,
            duplicates,
        )

    private suspend fun expandForDelete(
        group: EntryMergeGroupHost.GroupState,
        chapters: List<Chapter>,
        applyScanlatorFilter: Boolean = true,
    ) =
        mergeGroup.expandForDelete(
            group,
            chapters,
            { it.id },
            { mergedChapterProvider.stitchOf(mangaId) },
        ) { groupChaptersIn(it, group.ids, applyScanlatorFilter) }

    private suspend fun groupChaptersIn(
        ids: Set<Long>,
        members: LongArray = mergeGroup.relatedIds,
        applyScanlatorFilter: Boolean = false,
    ): List<Chapter> = members.flatMap {
        getMangaAndChapters.awaitChapters(it, applyScanlatorFilter)
    }.filter { it.id in ids }

    /** An unmerged entry's rows, each answering for itself. */
    private fun ownFlags(chapters: List<Chapter>, manga: Manga) =
        GroupChapterFlags(MergeScope.Group, chapters, chapters, emptyList(), { it.id }, { it.read }, { it.bookmark }) {
            downloadedIdsOf(chapters, emptyMap(), manga)
        }

    /** Raise a [FlatMetadata] row into its source's typed metadata; null when the source isn't a
     *  MetadataSource or nothing was stored. */
    private suspend fun raiseMetadata(flatMetadata: FlatMetadata?, targetMangaId: Long): RaisedSearchMetadata? {
        if (flatMetadata == null) return null
        val targetManga = getMangaAndChapters.awaitManga(targetMangaId)
        val metadataSource = sourceManager.get(targetManga.source)
            ?.getMainSource<MetadataSource<*, *>>() ?: return null
        return flatMetadata.raise(metadataSource.metaClass)
    }

    /** Resolve the source-switcher chips for the full group (empty when not merged). */
    private suspend fun buildMergeSources(ids: LongArray): List<EntryMergeSource> {
        if (ids.size <= 1) return emptyList()
        val sourceManager = sourceManager
        return ids.map { id ->
            val sourceManga = getMangaAndChapters.awaitManga(id)
            val sourceName = sourceManager.getOrStub(sourceManga.source).name
            EntryMergeSource(id, mergeMemberName(sourceName, sourceManga.title, sourceManga.isLocal()))
        }
    }

    /** Combine every grouped source's chapters into one aggregated, deduped, reading-ordered list.
     *  Suspend because [GetMangaWithChapters.subscribe] is; called from the suspend flatMapLatest. */
    private suspend fun mergedChaptersFlow(
        displayManga: Manga,
        group: EntryMergeGroupHost.GroupState,
    ): Flow<MergedChapters> {
        return combineSiblings(group) { siblings ->
            val mangaBySource = siblings.associate { (id, manga, _) -> id to manga }
            val chaptersBySource = siblings.associate { (id, _, chapters) -> id to chapters }
            // Read off the stored stitch, the same rows the library badge counts.
            val pooled = chaptersBySource.values.flatten()
            val stitch = mergedChapterProvider.stitchOf(displayManga.id)
            val stored = siblings.flatMap { it.stored }
            val merged = mergedChapterProvider.merged(pooled, stitch)
            val sources = mangaBySource.values.associate { it.id to sourceManager.getOrStub(it.source) }
            val isInstalled = { mangaId: Long -> sources[mangaId].let { it != null && it !is StubSource } }
            val served = unifiedViewMember(displayManga.id, group.ids.asList(), isInstalled)
            MergedChapters(
                manga = displayManga.withGroupChapterFlags(mangaBySource.values),
                chapters = merged,
                mangaBySource = mangaBySource,
                copies = pooled,
                evidence = stored,
                gapPresent = stored.gapPresent(),
                stitch = stitch,
                servedManga = mangaBySource[served]?.takeIf { served != displayManga.id },
                servedSource = sources[served]?.takeIf { served != displayManga.id },
                downloadTargets = DownloadTargets.of(group.mergeScope, pooled, merged, stitch, { it.id }) {
                    isInstalled(it.mangaId)
                },
                flags = {
                    group.rowFlags(pooled, merged, stitch, { it.id }, { it.read }, { it.bookmark }) {
                        downloadedIdsOf(pooled, mangaBySource, displayManga)
                    }
                },
                mismatchedSource = mismatchedSource(
                    chaptersBySource.mapValues { (_, chapters) -> chapters.associate { it.id to it.chapterNumber } },
                    stitch,
                )?.let(mangaBySource::get),
            )
        }
    }

    // Hide/unhide chapters (manga twin of the novel details mechanism, pinned by hiddenRows,
    // resolveHiddenChapterView and hiddenChapterIdsIn, which both call, and HiddenChapterResumeConformanceTest).
    // The hidden set is a pref of restore-stable "<source>|<chapterUrl>" keys; it filters Success.chapters
    // at assembly, so hidden chapters also drop from download-all, and Resume opens one only when nothing
    // else is unread. The in-app manga reader excludes them too (ReaderViewModel.chapterList), so
    // next/prev skips hidden.

    private data class HiddenChapters(
        val chapters: List<ChapterList.Item>,
        val showHidden: Boolean,
        val hasHiddenChapters: Boolean,
        val hiddenChapterIds: Set<Long>,
        val gapPresent: ChapterGap.Present,
        val resumeChapter: Chapter?,
        val storedChapters: List<Chapter>,
    )

    /** Drop hidden chapters from [items] unless the user is temporarily showing them, and compute the
     *  hide-related state. "Showing hidden" only holds while hidden chapters still exist, so unhiding
     *  the last one collapses the mode instead of leaving a stale toggle. The gap numbers were read
     *  before the drop, so a hidden chapter's number is never counted missing. */
    private fun applyHiddenChapters(
        items: List<ChapterList.Item>,
        merged: MergedChapters,
        downloadedOnly: Boolean,
        isHidden: (Chapter) -> Boolean,
    ): HiddenChapters {
        val isItemHidden = { item: ChapterList.Item -> isHidden(item.chapter) }
        val view = resolveHiddenChapterView(items, showHiddenFlow.value, isItemHidden)
        val hiddenChapterIds = hiddenChapterIdsIn(view.visible, view.showHidden, isItemHidden) { it.id }
        // Over every row, hidden ones last, which only this step still has.
        val resumeChapter = items.getNextUnread(merged.manga, downloadedOnly, isItemHidden)
        return HiddenChapters(
            view.visible,
            view.showHidden,
            view.hasHidden,
            hiddenChapterIds,
            merged.gapPresent,
            resumeChapter,
            items.map { it.chapter },
        )
    }

    fun hideSelected() = changeHidden(hides = true)

    /** Only reachable while hidden chapters are being shown. */
    fun unhideSelected() = changeHidden(hides = false)

    // Every copy the view's scope reaches, as a delete does, so a chapter hidden under All stays hidden when
    // another source comes to lead. On the app scope, so closing the page right after cannot drop it.
    private fun changeHidden(hides: Boolean) {
        val state = successState ?: return
        val rows = state.selectedRows().map { it.chapter }
        if (rows.isEmpty()) return
        toggleAllSelection(false)
        mergeGroup.changeHidden(appScope, hiddenChaptersPref, hides) { group ->
            expandForDelete(group, rows, applyScanlatorFilter = false)
                .mapTo(HashSet()) { it.hiddenKey(state.mergedMangaById[it.mangaId] ?: state.manga) }
        }
    }

    fun dismissMismatchedSource() {
        val key = (state.value as? State.Success)?.mismatchedSource?.warningKey() ?: return
        dismissedWarningsPref.getAndSet { it + key }
    }

    private fun Manga.warningKey() = hiddenChapterKey(source.toString(), url)

    fun toggleShowHidden() {
        showHiddenFlow.value = !showHiddenFlow.value
    }

    // The one selected chapter's number dialog, by the rule novels share (EditChapterNumber).
    fun showChapterNumberDialog() {
        successState?.selectedRows()?.singleOrNull()?.let { showChapterNumberDialog(it.id) }
    }

    // A marked chapter's dialog opens on its hint's suggestion.
    fun showChapterNumberDialog(chapterId: Long) {
        val state = successState ?: return
        val chapter = state.chapters.firstOrNull { it.id == chapterId }?.chapter ?: return
        viewModelScope.launchIO {
            val edit = editChapterNumber.edit(
                StoredType.MANGA,
                chapter.mangaId,
                chapter.url,
                chapter.name,
                chapter.chapterNumber,
                state.numberHints[chapterId]?.suggestion,
            )
            dialog.value = Dialog.ChapterNumber(edit)
        }
    }

    private fun List<Chapter>.numberHints(isHidden: (Chapter) -> Boolean): Map<Long, ChapterNumberHint.Hint> {
        return numberHintMemo.forOwners(
            this,
            id = { it.id },
            owner = { it.mangaId },
            sourceOrder = { it.sourceOrder },
            number = { it.chapterNumber },
            name = { it.name },
            dateUpload = { it.dateUpload },
            isHidden = isHidden,
        )
    }

    fun saveChapterNumber(edit: ChapterNumberEdit, number: Double?) {
        appScope.launch {
            editChapterNumber.save(edit, number)
            mergeActions.reread()
        }
        toggleAllSelection(false)
    }
    // RK <--

    /**
     * @throws IllegalStateException if the swipe action is [LibraryPreferences.ChapterSwipeAction.Disabled]
     */
    fun chapterSwipe(chapterItem: ChapterList.Item, swipeAction: LibraryPreferences.ChapterSwipeAction) {
        viewModelScope.launch {
            executeChapterSwipeAction(chapterItem, swipeAction)
        }
    }

    /**
     * @throws IllegalStateException if the swipe action is [LibraryPreferences.ChapterSwipeAction.Disabled]
     */
    private fun executeChapterSwipeAction(
        chapterItem: ChapterList.Item,
        swipeAction: LibraryPreferences.ChapterSwipeAction,
    ) {
        val chapter = chapterItem.chapter
        when (swipeAction) {
            // RK: toggled against what the row shows, which on a merged entry is the group's state.
            LibraryPreferences.ChapterSwipeAction.ToggleRead -> {
                markChaptersRead(listOf(chapter), !chapterItem.isRead)
            }
            LibraryPreferences.ChapterSwipeAction.ToggleBookmark -> {
                bookmarkChapters(listOf(chapter), !chapterItem.isBookmarked)
            }
            LibraryPreferences.ChapterSwipeAction.Download -> {
                runChapterDownloadActions(
                    items = listOf(chapterItem),
                    action = chapterItem.downloadState.swipeDownloadAction(), // RK: the novel swipe's own rule
                )
            }
            LibraryPreferences.ChapterSwipeAction.Disabled -> throw IllegalStateException()
        }
    }

    /**
     * Returns the next unread chapter or null if everything is read.
     */
    fun getNextUnreadChapter(): Chapter? {
        // RK: picked when the list is built, the one step that still has the hidden rows.
        return successState?.resumeChapter
    }

    // RK -->
    // The rows a bulk download picks from, one rule with novels.
    private fun downloadCandidates(): List<ChapterList.Item> =
        DownloadCandidates.rows(filteredChapters.orEmpty(), allChapters.orEmpty(), skipFiltered)
    // RK <--

    private fun startDownload(
        chapters: List<Chapter>,
        startNow: Boolean,
    ) {
        val state = successState ?: return // RK

        viewModelScope.launch {
            // The queueing outlives the screen, the add to library prompt doesn't
            // RK: awaited, so nothing more happens when nothing was queued
            val queued = appScope.async {
                // RK: a row whose source is gone fetches an installed source's copy of it, or nothing
                val copies = state.downloadTargets.of(chapters, { it.id }) { ids ->
                    groupChaptersIn(ids, applyScanlatorFilter = true)
                }
                if (startNow) {
                    val chapterId = copies.singleOrNull()?.id ?: return@async false // RK
                    downloadManager.startDownloadNow(chapterId)
                } else {
                    downloadChapters(copies) // RK
                }
                true
            }.await()
            if (!queued) return@launch
            if (!startNow) toggleAllSelection(false)

            // RK: the prompt and its once-per-screen rule are written once with novels
            addToLibraryOffer.afterDownload(isInLibrary = { isFavorited }) { toggleFavorite() }
        }
    }

    fun runChapterDownloadActions(
        items: List<ChapterList.Item>,
        action: ChapterDownloadAction,
    ) {
        when (action) {
            ChapterDownloadAction.START -> {
                startDownload(items.map { it.chapter }, false)
                if (items.any { it.downloadState == Download.State.ERROR }) {
                    downloadManager.startDownloads()
                }
            }
            ChapterDownloadAction.START_NOW -> {
                val chapter = items.singleOrNull()?.chapter ?: return
                startDownload(listOf(chapter), true)
            }
            ChapterDownloadAction.CANCEL -> {
                val chapterId = items.singleOrNull()?.id ?: return
                cancelDownload(chapterId)
            }
            ChapterDownloadAction.DELETE -> {
                deleteChapters(items.map { it.chapter })
            }
        }
    }

    fun runDownloadAction(action: DownloadAction) {
        // RK --> the shared candidate rows and the selection rule novels run too, in the order the
        // reader pages in, so "next N" queues the chapters it steps into. isRead and isBookmarked are
        // the any-source flags, so a chapter a grouped source has read or holds is not queued.
        val manga = successState?.manga ?: return
        val hidden = successState?.hiddenChapterIds.orEmpty()
        val items = downloadCandidates().associateBy { it.id }
        val chaptersToDownload = DownloadCandidates.forAction(
            items.values.map { it.chapter }.inReadingOrder(manga),
            action,
            isRead = { items.getValue(it.id).isRead },
            isBookmarked = { items.getValue(it.id).isBookmarked },
            isHidden = { it.id in hidden },
            isExcluded = { items.getValue(it.id).downloadState != Download.State.NOT_DOWNLOADED },
        )
        // RK <--
        if (chaptersToDownload.isNotEmpty()) {
            startDownload(chaptersToDownload, false)
        }
    }

    private fun cancelDownload(chapterId: Long) {
        // RK --> the row's own entry and the copy its download fetches, either of which may be queued, by
        // the row rule novels cancel by too
        val fetched = listOfNotNull((successState?.downloadTargets ?: DownloadTargets.OWN).idOf(chapterId))
        val activeDownloads = rowDownloadChapters(ChapterDownloadAction.CANCEL, listOf(chapterId), fetched) { it }
            .mapNotNull(downloadManager::getQueuedDownloadOrNull)
        if (activeDownloads.isEmpty()) return
        viewModelScope.launch {
            downloadManager.cancelQueuedDownloads(activeDownloads)
            activeDownloads.forEach { updateDownloadState(it.apply { status = Download.State.NOT_DOWNLOADED }) }
        }
        // RK <--
    }

    fun markPreviousChapterRead(pointer: Chapter) {
        val manga = successState?.manga ?: return
        val shown = filteredChapters.orEmpty().map { it.chapter }
        // RK: the shared rule for "the rows above this one", which novels mark by too.
        val previous = ReadingOrder.before(ReadingOrder.of(shown, manga.sortDescending())) { it == pointer }
        if (previous.isNotEmpty()) markChaptersRead(previous, true)
    }

    /**
     * Mark the selected chapter list as read/unread.
     * @param chapters the list of selected chapters.
     * @param read whether to mark chapters as read or unread.
     */
    fun markChaptersRead(chapters: List<Chapter>, read: Boolean) {
        toggleAllSelection(false)
        if (chapters.isEmpty()) return
        viewModelScope.launch {
            // RK: the write across the merge group and the tracker push are the step both details models run
            autoTrackOnMarkRead.setRead(mangaId, chapters, read)
        }
    }

    // RK --> shared with the novel details model, so a change to the tracker push reaches both
    private val autoTrackOnMarkRead = EntryAutoTrackOnMarkRead<Chapter>(
        appScope = appScope,
        context = context,
        snackbarHostState = snackbarHostState,
        trackerManager = trackerManager,
        trackPreferences = trackPreferences,
        expandToGroup = { expandToGroup(it) },
        writeRead = { chapters, read ->
            setReadStatus.await(read = read, chapters = chapters.toTypedArray()) !is SetReadStatus.Result.InternalError
        },
        ownerOf = Chapter::mangaId,
        trackedWith = { getTracksInGroup.groupIds(it) },
        trackedNumbers = { trackedChapterNumber.ofManga(it) },
        refresh = { refreshTracks.await(it) },
        pushProgress = { id, chapterNumber, read, confirm ->
            trackChapter.await(context, id, chapterNumber, read, confirm = confirm)
        },
    )
    // RK <--

    /**
     * Downloads the given list of chapters with the manager.
     * @param chapters the list of chapters to download.
     */
    private suspend fun downloadChapters(chapters: List<Chapter>) {
        // RK: read to resolve each chapter's owner below
        val state = successState ?: return
        // RK --> in a merged group, download each chapter from its own source-manga
        chapters.groupBy { it.mangaId }.forEach { (mangaId, group) ->
            downloadManager.downloadChapters(ownerOf(mangaId, state), group)
        }
        // RK <--
    }

    // RK --> chapter owner lookup for merged groups

    /**
     * RK: the manga a chapter belongs to. Read from the database when the screen's own map cannot
     * answer, which a source chip makes routine: it narrows that map to one source while an expanded
     * action carries the group's other copies, and resolving those to the screen's manga sent a delete
     * into the wrong source's download folder.
     */
    private suspend fun ownerOf(chapterMangaId: Long, state: State.Success): Manga =
        state.mergedMangaById[chapterMangaId]
            ?: state.manga.takeIf { it.id == chapterMangaId }
            ?: getMangaAndChapters.awaitManga(chapterMangaId)
    // RK <--

    /**
     * Bookmarks the given list of chapters.
     * @param chapters the list of chapters to bookmark.
     */
    fun bookmarkChapters(chapters: List<Chapter>, bookmarked: Boolean) {
        // RK: outlives a details screen closed right after the tap
        appScope.launchIO {
            // RK: bookmark the matching chapter in every grouped source too
            expandToGroup(chapters)
                .filterNot { it.bookmark == bookmarked }
                .map { ChapterUpdate(it.id) { bookmark = bookmarked } }
                .let { updateChapter.awaitAll(it) }
        }
        toggleAllSelection(false)
    }

    /**
     * Deletes the given list of chapter.
     *
     * @param chapters the list of chapters to delete.
     */
    fun deleteChapters(chapters: List<Chapter>) {
        val state = successState ?: return
        val view = mergeGroup.state.value // RK
        // Outlives the screen, which the delete dialog usually closes along with
        appScope.launch {
            try {
                // RK --> in a merged group, delete each chapter's download from its own source.
                // Expanded first: the row is downloaded when ANY copy holds the file, so deleting
                // only the shown copy would leave the row still reading as downloaded.
                val sourceManager = sourceManager
                expandForDelete(view, chapters).groupBy { it.mangaId }.forEach { (mangaId, group) ->
                    val owner = ownerOf(mangaId, state)
                    downloadManager.deleteChapters(group, owner, sourceManager.getOrStub(owner.source))
                }
                // RK <--
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e)
            }
        }
    }

    private fun downloadNewChapters(chapters: List<Chapter>) {
        appScope.launch {
            // RK --> a merged group's new chapters are judged against their own member, as novels' are
            val state = successState ?: return@launch
            // and queued once per merged chapter, if no other source's copy is held, as a library update does
            val eligible = chapters.groupBy { it.mangaId }.flatMap { (mangaId, owned) ->
                filterChaptersForDownload.await(ownerOf(mangaId, state), owned)
            }
            val chaptersToDownload =
                newChapterDownloads.among(StoredType.MANGA, eligible, { it.mangaId }, { it.id })
            // RK <--

            if (chaptersToDownload.isNotEmpty()) {
                downloadChapters(chaptersToDownload)
            }
        }
    }

    /**
     * Sets the read filter and requests an UI update.
     * @param state whether to display only unread chapters or all chapters.
     */
    fun setUnreadFilter(state: TriState) {
        val manga = successState?.manga ?: return

        val flag = when (state) {
            TriState.DISABLED -> Manga.SHOW_ALL
            TriState.ENABLED_IS -> Manga.CHAPTER_SHOW_UNREAD
            TriState.ENABLED_NOT -> Manga.CHAPTER_SHOW_READ
        }
        changeChapterSettings(manga) { setMangaChapterFlags.awaitSetUnreadFilter(it, flag) } // RK
    }

    /**
     * Sets the download filter and requests an UI update.
     * @param state whether to display only downloaded chapters or all chapters.
     */
    fun setDownloadedFilter(state: TriState) {
        val manga = successState?.manga ?: return

        val flag = when (state) {
            TriState.DISABLED -> Manga.SHOW_ALL
            TriState.ENABLED_IS -> Manga.CHAPTER_SHOW_DOWNLOADED
            TriState.ENABLED_NOT -> Manga.CHAPTER_SHOW_NOT_DOWNLOADED
        }

        changeChapterSettings(manga) { setMangaChapterFlags.awaitSetDownloadedFilter(it, flag) } // RK
    }

    /**
     * Sets the bookmark filter and requests an UI update.
     * @param state whether to display only bookmarked chapters or all chapters.
     */
    fun setBookmarkedFilter(state: TriState) {
        val manga = successState?.manga ?: return

        val flag = when (state) {
            TriState.DISABLED -> Manga.SHOW_ALL
            TriState.ENABLED_IS -> Manga.CHAPTER_SHOW_BOOKMARKED
            TriState.ENABLED_NOT -> Manga.CHAPTER_SHOW_NOT_BOOKMARKED
        }

        changeChapterSettings(manga) { setMangaChapterFlags.awaitSetBookmarkFilter(it, flag) } // RK
    }

    /**
     * Sets the active display mode.
     * @param mode the mode to set.
     */
    fun setDisplayMode(mode: Long) {
        val manga = successState?.manga ?: return

        changeChapterSettings(manga) { setMangaChapterFlags.awaitSetDisplayMode(it, mode) } // RK
    }

    fun setChapterThumbnail(enabled: Boolean) {
        val manga = successState?.manga ?: return
        val flag = if (enabled) Manga.CHAPTER_THUMBNAIL_MASK else 0L
        changeChapterSettings(manga) { setMangaChapterFlags.awaitSetChapterThumbnail(it, flag) } // RK
    }

    /**
     * Sets the sorting method and requests an UI update.
     * @param sort the sorting mode.
     */
    fun setSorting(sort: Long) {
        val manga = successState?.manga ?: return

        changeChapterSettings(manga) { setMangaChapterFlags.awaitSetSortingModeOrFlipOrder(it, sort) } // RK
    }

    fun setCurrentSettingsAsDefault(applyToExisting: Boolean) {
        val manga = successState?.manga ?: return
        viewModelScope.launch {
            appScope.launch {
                libraryPreferences.setChapterSettingsDefault(manga)
                if (applyToExisting) {
                    setMangaDefaultChapterFlags.awaitAll()
                }
            }.join()
            snackbarHostState.showSnackbar(message = context.stringResource(MR.strings.chapter_settings_updated))
        }
    }

    fun resetToDefaultSettings() {
        val manga = successState?.manga ?: return
        changeChapterSettings(manga) { setMangaDefaultChapterFlags.await(it) } // RK
    }

    // RK --> a merged series shares one chapter setting, so [change] writes the opened manga, read fresh, from the
    // setting it shows, the settings owner's, and every other member takes the result (GroupChapterSettings)
    private fun changeChapterSettings(manga: Manga, change: suspend (Manga) -> Unit) {
        appScope.launch {
            chapterSettings.change(manga.id, mergeGroup.relatedIds.asList(), change)
        }
    }
    // RK <--

    // RK --> chapter selection routes through the shared kernel, so manga, novels and every other
    // multi-select surface answer a range the same way. A long press ranges from the last row you
    // touched; a tap toggles one row. Each verb starts from the selection the rows show, retained to them:
    // [visible] is what the screen shows, which its own filters (Only copies, a volume) narrow further.
    fun toggleSelection(item: ChapterList.Item, fromLongPress: Boolean = false, visible: List<Long>) {
        chapterSelection.update { held ->
            val shown = EntrySelection.retain(held, visible)
            if (fromLongPress) {
                EntrySelection.rangeOrToggle(shown, item.id, visible)
            } else {
                EntrySelection.toggle(shown, item.id)
            }
        }
    }

    fun toggleAllSelection(selected: Boolean) {
        if (!selected) {
            chapterSelection.value = EntrySelection.clear()
            return
        }
        selectAll(successState?.processedChapters?.map { it.id } ?: return)
    }

    fun selectAll(visible: List<Long>) {
        chapterSelection.update { EntrySelection.selectAll(EntrySelection.retain(it, visible), visible) }
    }

    fun invertSelection(visible: List<Long>) {
        chapterSelection.update { EntrySelection.invert(EntrySelection.retain(it, visible), visible) }
    }

    /** Selects every row of [block], or drops them all when each one is selected: a bulk verb, like novels'. */
    fun toggleBlock(block: List<Long>, visible: List<Long>) {
        chapterSelection.update { EntrySelection.toggleBlock(EntrySelection.retain(it, visible), block) }
    }

    // Read from the selection, as the state catches up with a selection only after it's been made
    private fun State.Success.selectedRows(): List<ChapterList.Item> =
        chapterSelection.value.let { held -> processedChapters.filter { it.id in held } }

    /** The selected rows, for the shared details adapter's verbs. */
    fun selectedChapterRows(): List<ChapterList.Item> = successState?.selectedRows().orEmpty()

    /** Translate, Translate again and Delete translation for picked chapters; a merged series shares the switch. */
    val translationVerbs = ChapterTranslationVerbs.of<Chapter>(
        translationActions,
        StoredType.MANGA,
        viewModelScope,
        appScope,
        snackbarHostState,
        context,
        { toggleAllSelection(false) },
        members = { mergeGroup.relatedIds.asList() },
        picked = { it.toPicked() },
        mergeScope = { mergeGroup.state.value.mergeScope },
    )

    // Only a downloaded chapter is queued: the queue reads a manga chapter's pages from its download
    fun translateDownloaded() {
        translationVerbs.translate(
            successState?.chapters.orEmpty().filter {
                it.isDownloaded
            }.map { it.chapter },
            false,
        )
    }

    fun translateSelected(again: Boolean) {
        val (downloaded, online) = selectedChapterRows().partition { it.isDownloaded }
        translationVerbs.translate(downloaded.map { it.chapter }, again, left = online.size)
    }

    fun deleteSelectedTranslations() = translationVerbs.delete(selectedChapterRows().map { it.chapter })

    /** The [selected] chapters on the device written into [tree], each as a CBZ of its translated pages. */
    fun exportPages(selected: Collection<Long>, tree: Uri) {
        val picked = successState?.chapters.orEmpty().filter { it.id in selected && it.isDownloaded }
            .map { it.chapter.toPicked() }
        toggleAllSelection(false)
        if (picked.isEmpty()) {
            viewModelScope.launch {
                snackbarHostState.showSnackbar(context.stringResource(MR.strings.translation_export_none_downloaded))
            }
            return
        }
        context.contentResolver.takePersistableUriPermission(
            tree,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        // Each row as Translate queues it: a merged row's copy on the device, under which its translation is kept
        val scope = mergeGroup.state.value.mergeScope
        appScope.launchIO {
            val ids = translationActions.translatedIn(StoredType.MANGA, picked, scope).map { it.id }.distinct()
            MangaPagesExportWorker.start(context, ids, tree)
        }
    }
    // RK <--

    // Chapters list - end

    sealed interface Dialog {
        data class ChangeCategory(
            val manga: Manga,
            val initialSelection: List<CheckboxState<Category>>,
        ) : Dialog
        data class DeleteChapters(val chapters: List<Chapter>) : Dialog

        // RK: confirm clearing downloads, the target captured when it opened
        data class ClearDownloads(val target: ClearDownloadsTarget) : Dialog

        // RK: correct one chapter's number, the chapter read when it opened
        data class ChapterNumber(val edit: ChapterNumberEdit) : Dialog

        // RK: the adder's whole prompt in place of duplicates, so its groups, labels and grouping offer reach
        // the shared dialog as one value
        data class DuplicateManga(val manga: Manga, val prompt: DuplicatePrompt<MangaWithChapterCount, Long>) : Dialog
        data class Migrate(val target: Manga, val current: Manga) : Dialog
        data class SetFetchInterval(val manga: Manga) : Dialog

        // RK: a local series whose folder is gone, and the folders holding its files it may be linked to
        data class RelinkSeries(val title: String, val candidates: List<String>) : Dialog
        data object SettingsSheet : Dialog
        data class FullCover(val volume: EntryChapterListItem.Volume?) : Dialog // RK: a picked volume's cover

        // RK: manage the grouped sources (reorder / split / remove). Rows arrive trunk-first (primary on
        // top); isOverridden gates the reset action.
        data class ManageSources(
            val sources: List<EntryManageSourceInfo>,
            val isOverridden: Boolean,
        ) : Dialog

        // RK: confirm removing a favorited E-Hentai gallery, with an opt-in "also remove from account".
        data class EhRemoveFavorite(val manga: Manga) : Dialog

        // RK: the heart's remove asking about every grouped source, rendered by the shared host.
        data class RemoveFromLibrary(val removal: DetailsRemoval) : Dialog

        // RK: shared edit-info editor; carries the raw source manga (each field is saved only when it
        // differs from these).
        data class EditMangaInfo(val manga: Manga) : Dialog
    }

    // RK: a related-carousel candidate plus whether the library already holds that series.
    data class RelatedMangaItem(val candidate: RelatedMangaCandidate, val inLibrary: Boolean)

    fun dismissDialog() {
        dialog.value = null
    }

    fun showDeleteChapterDialog(chapters: List<Chapter>) {
        dialog.value = Dialog.DeleteChapters(chapters)
    }

    // RK -->

    fun showEditMangaInfoDialog() {
        val manga = successState?.manga ?: return
        dialog.value = Dialog.EditMangaInfo(manga)
    }

    /** Persist edits as a non-destructive per-field override against the raw source [manga]. */
    fun saveMangaInfo(manga: Manga, edited: EntryEditInfoUi) {
        appScope.launch {
            setCustomMangaInfo.set(edited.toCustomMangaInfo(manga))
        }
        dismissDialog()
    }

    /** Clear every override, so all fields track the source again. */
    fun resetMangaInfo(manga: Manga) {
        appScope.launch { resetEntryInfo.await(EntryId.Manga(manga.id)) }
        dismissDialog()
    }

    /** Bound trackers eligible for "Fill from tracker" (self-hosted enhanced trackers can't autofill). */
    suspend fun autofillCandidates(): List<Pair<Track, Tracker>> =
        buildTrackerAutofillCandidates(getTracksInGroup.await(mangaId), trackerManager)

    suspend fun fetchTrackerMetadata(track: Track, tracker: Tracker): TrackMangaMetadata =
        tracker.getMangaMetadata(track)

    suspend fun mergedSourceTags(): List<String>? =
        groupSourceTags(mergeGroup.relatedIds) { getMangaAndChapters.awaitManga(it).genre }

    // RK: shared source split / remove / reorder actions (the snackbar-with-undo logic both details
    // models run). showManageSourcesDialog stays here: its body genuinely diverges.
    val mergeActions = EntryMergeActionHost(
        scope = viewModelScope,
        appScope = appScope,
        snackbarHostState = snackbarHostState,
        context = context,
        group = mergeGroup,
        anchorId = { mangaId },
        mergeManager = mergeManager,
        dismissDialog = ::dismissDialog,
        removal = removeMangaFromLibrary,
        offerToDeleteDownloads = ::promptDeleteDownloadsOnRemoved,
        volumes = combineLocalVolumes,
    )

    /** Switch the chapter list to a single grouped source, or null for the unified merged view. */
    fun selectSource(sourceMangaId: Long?) = mergeGroup.selectSource(sourceMangaId)

    /** Header source label: the localized unified ("All") label for the merged all-view, else the active
     *  source's display name. Resolved here (the model has the context) so MangaEntryAdapter's neutral-state
     *  mapping needs no composable. Mirrors NovelDetailsViewModel.headerSourceName, pinned by
     *  headerNamesWholeGroup (HeaderSourceTest), which both call. */
    fun headerSourceName(state: State.Success): String =
        if (headerNamesWholeGroup(state.mergeSources.size, state.selectedSourceMangaId)) {
            context.stringResource(MR.strings.merge_unified)
        } else {
            state.shownSource.getNameForMangaInfo(sourcePreferences)
        }

    /** The library query for the header's source, or null where the header names the whole merged group. */
    fun headerSourceQuery(state: State.Success): String? =
        if (headerNamesWholeGroup(state.mergeSources.size, state.selectedSourceMangaId)) {
            null
        } else {
            sourceKeyQuery(state.shownSource.id.toString())
        }

    fun showManageSourcesDialog() {
        val state = successState ?: return
        // Use the full group (stable) so the dialog works even while viewing a single source chip.
        if (state.mergeSources.size <= 1) return
        viewModelScope.launchIO {
            val ids = state.mergeSources.map { it.id }
            // Order the rows by the same ranking aggregation uses, so the primary source opens on top even
            // under the global order (no override). memberRanking non-empty == override on.
            val memberRanking = mergeManager.overrideRankingMemberIds(mangaId)
            val chaptersBySource = ids.associateWith {
                getMangaAndChapters.awaitChapters(it, applyScanlatorFilter = true)
            }
            val ranked = mergedChapterProvider.rankedMemberIds(ids, memberRanking)
            val orderedSources = ranked.mapNotNull { id ->
                state.mergeSources.find { it.id == id }
                    ?.let {
                        val isLocal = getMangaAndChapters.awaitManga(id).isLocal()
                        EntryManageSourceInfo(it.id, it.sourceName, chaptersBySource[id]?.size ?: 0, isLocal)
                    }
            }
            dialog.value = Dialog.ManageSources(orderedSources, memberRanking.isNotEmpty())
        }
    }
    // RK <--

    // RK --> related-mangas carousel (recommendations)
    private var relatedLoadStarted = false

    /**
     * Suspend until the initial details/chapter fetch settles. Returns at once when nothing is
     * refreshing (a library entry that needed no fetch). `fetchAllFromSource` swallows its own
     * failures, so the flag always clears and this cannot stall the carousel.
     */
    private suspend fun awaitOwnDataLoaded() {
        isRefreshingData.first { !it }
    }

    /** Load the related carousel once per screen open. Serves a fresh cache hit instantly; otherwise
     *  streams source-native related, marking which candidates are already in the library. */
    fun loadRelatedMangas() {
        if (relatedLoadStarted) return
        // Gate before any work: the carousel self-hides on an empty pool, so an early return both
        // hides the row and spares the source every request the load would have made. In-menu placement
        // still loads (the recommendations screen reads the same cache); only the inline row is hidden.
        if (!recommendationPreferences.enableRelatedMangas.get()) return
        val state = successState ?: return
        val source = state.source as? CatalogueSource ?: return
        relatedLoadStarted = true
        // An empty, incomplete entry marks the load as running, so "See all" spins only while one is.
        val cached = relatedMangaCache.get(state.manga.id)
        if (cached == null) {
            val _ = relatedMangaCache.put(state.manga.id, RelatedPool.EMPTY, isComplete = false)
        }
        // Bootstrap / refresh the taste cache out of band (never on the carousel's critical path);
        // the profile read below uses whatever is already cached, the pull lands for the next open.
        viewModelScope.launchIO { refreshTrackerLibrary.refreshIfStale() }
        val mangaId = state.manga.id
        viewModelScope.launchIO {
            // Stream switches, hide filter, ranker and taste, applied on read so a settings change is never
            // baked into the cache.
            val assembly = prepareRecommendationAssembly.await()
            // Shown off the cache and the live library, as "See all" is, so a title added after the
            // assembly was built still reads as in the library here.
            val entries = relatedMangaCache.observe(mangaId)
            launch {
                combine(entries.filterNotNull(), relatedLibraryKeys.of(entries)) { entry, keys ->
                    applyRelated(entry.pool, assembly, keys)
                }.collect {}
            }
            if (cached != null) {
                if (cached.isComplete && relatedMangaCache.isFresh(cached)) return@launchIO
            } else {
                extras.update { it.copy(relatedLoading = true) }
            }
            // The entry's own details and chapters come first: both hit the same host, and a source
            // that paces its requests would otherwise spend them on suggestions while the reader is
            // still waiting for the chapter list. Flagging the load above first means the skeleton
            // holds the row's space meanwhile, so nothing shifts when the results land.
            awaitOwnDataLoaded()
            val pool = relatedMangasLoader.load(
                manga = state.manga.toSManga(),
                source = source,
                tracks = getTracksInGroup.await(state.manga.id),
                currentGenres = state.manga.genre.orEmpty(),
                // Each snapshot is cached (incomplete) so "See all" fills mid-load. Both puts keep what the
                // cache holds, so a stale refresh never shrinks a full pool mid-stream or empties it.
                onUpdate = { val _ = relatedMangaCache.put(mangaId, it, isComplete = false) },
            )
            val _ = relatedMangaCache.put(mangaId, pool)
            extras.update { it.copy(relatedLoading = false) }
        }
    }

    private fun applyRelated(
        pool: RelatedPool,
        assembly: RecommendationAssembly,
        libraryKeys: Set<Pair<String, Long>>,
    ) {
        val items = assembly.assemble(pool, cap = CAROUSEL_CAP)
            .map { RelatedMangaItem(it, assembly.hideFilter.isInLibrary(it, libraryKeys)) }
        // The count is of everything "See all" shows, which is the same assembly without the cap.
        val total = pool.candidates.count(assembly::shows)
        extras.update { it.copy(relatedItems = items, relatedTotalCount = total) }
    }

    /** See [localIdOf], which the See-all grid shares. */
    suspend fun resolveRelatedToLocalId(candidate: RelatedMangaCandidate): Long? =
        networkToLocalManga.localIdOf(candidate)
    // RK <--

    fun showSettingsDialog() {
        dialog.value = Dialog.SettingsSheet
    }

    fun showCoverDialog(volume: EntryChapterListItem.Volume?) { // RK: volume
        dialog.value = Dialog.FullCover(volume) // RK
    }

    fun showMigrateDialog(duplicate: Manga) {
        val manga = successState?.manga ?: return
        dialog.value = Dialog.Migrate(target = manga, current = duplicate)
    }

    fun setExcludedScanlators(excludedScanlators: Set<String>) {
        // RK --> written to each source on screen, applying only what the dialog changed, on the app scope
        // so leaving the page part way cannot leave the sources filtered apart
        val shown = successState?.excludedScanlators ?: return
        val targets = mergeGroup.state.value.viewedIds(mangaId)
        appScope.launchIO {
            saveScanlatorFilter(
                targets,
                shown,
                excludedScanlators,
                getExcludedScanlators::await,
                setExcludedScanlators::await,
            )
        }
        // RK <--
    }

    sealed interface State {
        @Immutable
        data object Loading : State

        // RK: the id has no row; the shared details page draws it (EntryDetailsScreenState.NotFound)
        @Immutable
        data object NotFound : State

        @Immutable
        data class Success(
            val manga: Manga,
            val source: Source,
            // RK: sourceName is headerSourceName, which names the whole group of a merged series
            val isFromSource: Boolean,
            val chapters: List<ChapterList.Item>,
            // RK: per-source manga for a merged group (key: mangaId), empty when not merged. Lets
            // chapter actions (download/delete) target each chapter's own source.
            val mergedMangaById: Map<Long, Manga> = emptyMap(),
            // RK: the grouped sources for the switcher chips, and the selected one (null = unified).
            val mergeSources: List<EntryMergeSource> = emptyList(),
            val selectedSourceMangaId: Long? = null,
            // RK: per-source metadata for the info box when a chip is active (null = unified -> primary).
            val mergeDisplayManga: Manga? = null,
            val mergeDisplaySource: Source? = null,
            // RK: the All view's installed stand-in for an anchor whose source is gone (MergedChapters.servedManga)
            val mergeServedManga: Manga? = null,
            val mergeServedSource: Source? = null,
            // RK: the copy each row's download fetches (MergedChapters.downloadTargets)
            val downloadTargets: DownloadTargets = DownloadTargets.OWN,
            // RK: a row a reader opens as another source's copy, to that copy, which its translation is kept under
            // (GroupChapterFlags.copiesElsewhere)
            val copiesElsewhere: Map<Long, Chapter> = emptyMap(),
            // RK: the merged source the page warns about (mismatchedSource), null once the user closed it
            val mismatchedSource: Manga? = null,
            // RK: whose folder Open folder opens, null hiding it and Clear downloads (downloadFolderOwner).
            val downloadFolderOwner: Manga? = null,
            // RK: the active source's raised gallery metadata (adult/metadata sources), drives the
            // namespaced tag chips + gallery-info block; null when the source has no metadata.
            val galleryMetadata: RaisedSearchMetadata? = null,
            // RK: related-mangas carousel (recommendations), loaded lazily when the screen opens.
            // relatedItems is capped to CAROUSEL_CAP; relatedTotalCount is the full filtered pool size
            // behind the "See all (N)" affordance.
            val relatedItems: List<RelatedMangaItem> = emptyList(),
            val relatedTotalCount: Int = 0,
            val relatedLoading: Boolean = false,
            val availableScanlators: Set<String>,
            val excludedScanlators: Set<String>,
            val trackingCount: Int = 0,
            val hasLoggedInTrackers: Boolean = false,
            val isRefreshingData: Boolean = false,
            val dialog: Dialog? = null,
            // RK: hasPromptedToAddBefore moved to AddToLibraryOffer, shared with novels
            val hideMissingChapters: Boolean = false,
            val downloadedOnly: Boolean = false,
            // RK: hide/unhide chapters. showHidden is the transient reveal toggle; hiddenChapterIds are
            // the currently-shown hidden rows (for dimming), only populated while showing hidden.
            val showHidden: Boolean = false,
            val hasHiddenChapters: Boolean = false,
            val hiddenChapterIds: Set<Long> = emptySet(),
            // RK: the numbers the missing-chapter markers count against, taken before hidden rows and the
            // filters drop any, so hiding a chapter never makes a gap.
            val gapPresent: ChapterGap.Present = ChapterGap.Present.NONE,
            // RK: the chapters whose number is out of line with their own source's list, by chapter id.
            val numberHints: Map<Long, ChapterNumberHint.Hint> = emptyMap(),
            // RK: where Resume opens, hidden chapters last (getNextUnread); null when everything is read.
            val resumeChapter: Chapter? = null,
            // RK: every chapter before hidden rows drop, whose volumes the volume dialogs act on.
            val storedChapters: List<Chapter> = emptyList(),
            // RK: includes excluded groups and the copies collapsed in a merged list.
            val duplicateEvidence: List<Chapter> = storedChapters,
            // RK: the manga's custom-info overlay (null = none), applied at the display layer via
            // Manga.withCustomInfo. Never folded into the raw `manga` field above, which stays
            // source-accurate for tracker search, refresh, duplicate detection, downloads, etc.
            val customInfo: CustomMangaInfo? = null,
            // RK: the selected source chip's own overlay, read for its cover alone (shownManga).
            val chipCustomInfo: CustomMangaInfo? = null,
            // RK: cover-derived tint, null until extracted. Always extracted, since edit info tints from it;
            // the screen applies it only when cover theming is on.
            val seedColor: Color? = null,
            // RK: page-preview thumbnails (adult sources) + how many rows to show (0 = off).
            val pagePreviewsState: PagePreviewState = PagePreviewState.Unused,
            val previewsRowCount: Int = 0,
            // RK: the shown member's web page (ShownWebPage), null hiding WebView, Share and Copy link
            val webPage: EntryWebPage? = null,
        ) : State {
            // RK -->
            // EH/EXH galleries are tags-as-content with no description, so default the info box
            // to expanded in the library too (Mihon only auto-expands when arriving from a source).
            val isMetadataSource: Boolean
                get() = source.getMainSource<MetadataSource<*, *>>() != null

            // The member the page shows, and its source: the selected chip's, else the anchor's. Writes
            // (favourite, tracking, migrate) stay on [manga].
            val shownManga: Manga get() = mergeDisplayManga ?: manga
            val shownSource: Source get() = mergeDisplaySource ?: source

            // What downloads and opens the web page go through, and whose interval the page shows and sets:
            // the shown member, except that the All view serves an installed one for a missing anchor.
            val servingSource: Source get() = mergeDisplaySource ?: mergeServedSource ?: source
            val intervalManga: Manga get() = mergeServedManga ?: manga
            // RK <--

            val processedChapters by lazy {
                chapters.applyFilters(manga, downloadedOnly).toList()
            }

            // RK: isAnySelected and its siblings moved to EntryDetailsScreenState (selectionMode, hasStarted)

            val chapterListItems by lazy {
                if (hideMissingChapters) {
                    return@lazy processedChapters
                }

                // RK -->
                // The shared rule places the marker for novels too, and declines a gap whose two
                // sides come from different sources of a group or whose number the name does not
                // support.
                ChapterGap.withMarkers(
                    processedChapters,
                    neighbourOf = { it.gapNeighbour },
                    isHidden = { it.id in hiddenChapterIds },
                    present = gapPresent,
                    descending = manga.sortDescending(),
                    row = { it },
                ) { before, after, missingCount ->
                    ChapterList.MissingCount(
                        id = "${before?.id}-${after?.id}",
                        count = missingCount,
                    )
                }
                // RK <--
            }

            // RK: the header's count covers what the markers would, and the pref hides both
            val missingChapterCount by lazy {
                if (hideMissingChapters) return@lazy 0
                ChapterGap.total(
                    processedChapters,
                    { it.gapNeighbour },
                    { it.id in hiddenChapterIds },
                    gapPresent,
                    manga.sortDescending(),
                )
            }

            val scanlatorFilterActive: Boolean
                get() = excludedScanlators.intersect(availableScanlators).isNotEmpty()

            val filterActive: Boolean
                get() = scanlatorFilterActive || manga.chaptersFiltered(downloadedOnly)

            // RK: upstream's private copy of the top-level applyFilters is deleted, so the list runs the
            //     one copy MergedChapterFilterConformanceTest pins rather than a twin that could drift.
        }
    }
}

@Immutable
sealed class ChapterList {
    @Immutable
    data class MissingCount(
        val id: String,
        val count: Int,
    ) : ChapterList()

    @Immutable
    data class Item(
        val chapter: Chapter,
        val downloadState: Download.State,
        val selected: Boolean = false,
        // RK: read and bookmarked as the user sees them, the merge group's answer (GroupMarks), so a
        // chapter read on any source reads as read here, matching the library's unread count. Kept apart
        // from chapter.read, which stays the row's own DB truth because tracker sync, delete-after-read
        // and mark-unread act on the real row.
        val isRead: Boolean,
        val isBookmarked: Boolean, // RK
        // RK: read from the name once, when the row is built, since a download's status copies the row
        // on every change and the missing-chapter markers ask every row on each copy.
        val gapNeighbour: ChapterGap.Neighbour = chapter.toGapNeighbour(),
    ) : ChapterList() {
        val id = chapter.id
        val isDownloaded = downloadState == Download.State.DOWNLOADED
    }
}

// RK: page-preview thumbnail state for the details screen (adult/EXH sources).
sealed interface PagePreviewState {
    data object Unused : PagePreviewState
    data object Loading : PagePreviewState
    data class Success(val pagePreviews: List<PagePreview>) : PagePreviewState
    data class Error(val error: Throwable) : PagePreviewState
}

// RK: the per-field overrides, by the rule edit info shares with novels.
private fun EntryEditInfoUi.toCustomMangaInfo(source: Manga) =
    overridesOver(source.toEntryEditInfoUi(emptyList()), SManga.UNKNOWN.toLong()).let {
        CustomMangaInfo(
            mangaId = source.id,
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
