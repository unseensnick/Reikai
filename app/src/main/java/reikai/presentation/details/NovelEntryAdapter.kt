package reikai.presentation.details

import androidx.lifecycle.viewModelScope
import eu.kanade.presentation.manga.DownloadAction
import eu.kanade.presentation.manga.components.ChapterDownloadAction
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.model.TrackMangaMetadata
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import reikai.data.novel.expectedNextUpdate
import reikai.domain.chapter.ChapterNumberEdit
import reikai.domain.entry.EntryId
import reikai.domain.entry.knownTitles
import reikai.domain.entry.seriesAltTitles
import reikai.domain.library.StoredType
import reikai.domain.library.TagAliases
import reikai.domain.library.labelledTags
import reikai.domain.merge.GroupMarks
import reikai.domain.merge.coverFallbacks
import reikai.domain.novel.NovelChapterListEntry
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelCover
import reikai.domain.novel.model.asNovelCover
import reikai.domain.reader.ChapterProgress
import reikai.presentation.components.DownloadProgress
import reikai.presentation.components.UndatedChapterDate
import reikai.presentation.components.chapterSubtitle
import reikai.presentation.components.mergeSourceLabels
import reikai.presentation.components.progressWhileUnread
import reikai.presentation.novel.details.NovelCoverViewModel
import reikai.presentation.novel.details.NovelDetailsState
import reikai.presentation.novel.details.NovelDetailsViewModel
import reikai.presentation.selection.EntrySelection
import reikai.translate.TranslatedSeries
import reikai.translate.translatedChapter
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.track.model.Track

/** A details row for a novel chapter, read and bookmarked as the merge group's [marks] answer for it. */
internal fun NovelChapter.toEntryChapter(
    sourceName: String?,
    marks: GroupMarks,
    downloadState: Download.State,
    numberHinted: Boolean,
): EntryChapterListItem.Chapter {
    // Read on any source of the merge group, matching the manga side and the badge.
    val shownRead = marks.isRead(id, read)
    return EntryChapterListItem.Chapter(
        id = id,
        name = name,
        subtitle = chapterSubtitle(sourceName, scanlator, details, match.language),
        read = shownRead,
        bookmark = marks.isBookmarked(id, bookmark),
        dateUpload = dateUpload,
        chapterNumber = chapterNumber,
        progress = progressWhileUnread(ChapterProgress.Percent(lastTextProgress), shownRead),
        downloadState = downloadState,
        numberHinted = numberHinted,
    )
}

/**
 * Adapts the live [NovelDetailsViewModel] to the neutral [EntryDetailsBehavior]. The model keeps its
 * own novel-typed state machine; this maps [NovelDetailsState] to [EntryDetailsScreenState] and
 * forwards neutral actions to the model's methods, resolving a neutral chapter id back to a
 * [NovelChapter] where one is needed. Symmetric with the manga adapter, so one shared
 * `EntryDetailsContent` can drive both content types. Novel-only actions stay off the interface.
 */
class NovelEntryAdapter(
    private val model: NovelDetailsViewModel,
    private val coverViewModelFactory: NovelCoverViewModel.Factory,
    override val duplicateMarking: DuplicateMarking,
    override val volumePicking: VolumePicking,
    tagAliases: Flow<TagAliases>,
    finished: FinishedOf = { flowOf(emptyMap()) },
    translations: DetailsPageTranslations? = null,
) : EntryDetailsBehavior {

    private val duplicatesMemo = DuplicateMarksMemo<NovelChapter>()

    private val volumeInputs = DetailsVolumeInputs(volumePicking, StoredType.NOVELS)

    // Each row to its chapter under its own member of a merged series, where its translations are kept: for a row
    // a reader opens as another source's copy, that copy, which the queue translates
    private val translated = model.state.map { state ->
        val loaded = state as? NovelDetailsState.Loaded ?: return@map emptyList()
        val owners = (loaded.groupNovels + loaded.novel).associateBy { it.id }
        loaded.chapters.mapNotNull { row ->
            val chapter = loaded.copiesElsewhere[row.id] ?: row
            owners[chapter.novelId]?.let { row.id to translatedChapter(it, chapter) }
        }
    }

    override val translation = translations?.of(model.viewModelScope, translated)

    override val state: StateFlow<EntryDetailsScreenState> =
        model.neutralDetailsState(
            model.state,
            duplicateMarking.marks,
            volumeInputs,
            tagAliases,
            finished.byRow(translated),
            translation,
        ) {
                state,
                marks,
                aliases,
            ->
            state.toNeutral(marks, aliases)
        }

    override fun setOnlyCopies(on: Boolean) = volumeInputs.setOnlyCopies(on)

    // A novel chapter is one request, so there is no percentage to report while it runs.
    override fun downloadProgress(chapterId: Long) = DownloadProgress.Unsupported

    private fun NovelDetailsState.toNeutral(marks: CopyMarks?, aliases: TagAliases): EntryDetailsScreenState =
        when (this) {
            NovelDetailsState.Loading -> EntryDetailsScreenState.Loading
            NovelDetailsState.NotFound -> EntryDetailsScreenState.NotFound
            is NovelDetailsState.Loaded -> toNeutralLoaded(marks, aliases)
        }

    private fun NovelDetailsState.Loaded.toNeutralLoaded(
        marks: CopyMarks?,
        aliases: TagAliases,
    ): EntryDetailsScreenState.Loaded {
        val sibling = displayNovel.takeIf { it.id != novel.id }
        val display = shownNovel(novel, sibling, customInfo, chipCustomInfo)
        val tags = shownTags(
            wholeGroup = headerNamesWholeGroup(mergeSources.size, selectedSourceNovelId),
            shown = display.genre,
            custom = customInfo?.genre,
            anchor = novel.genre,
            members = groupNovels.map { it.genre },
        )
        val labelled = tags?.let { labelledTags(it, aliases) }
        return EntryDetailsScreenState.Loaded(
            entryId = EntryId.Novel(novel.id),
            viewedEntryId = displayNovel.id,
            details = EntryDetailsUiState(
                header = display.toEntryHeader(
                    sourceName = model.headerSourceName(this),
                    sourceState = sourceState,
                    sourceQuery = model.headerSourceQuery(this),
                    // Only the All view stands for the group; a chip shows its own source's cover.
                    coverFallbacks = if (headerNamesWholeGroup(mergeSources.size, selectedSourceNovelId)) {
                        coverFallbacks(novel.id, groupNovels) { it.id }
                    } else {
                        emptyList()
                    },
                    altTitles = seriesAltTitles(
                        display.title,
                        altTitleMembers(mergeSources.size, selectedSourceNovelId, groupNovels, displayNovel)
                            .knownTitles({ it.title }, { it.details }),
                        customInfo?.altTitles.orEmpty(),
                    ),
                ),
                favorite = novel.favorite,
                trackingCount = trackingCount,
                hasLoggedInTrackers = hasLoggedInTrackers,
                nextUpdate = intervalNovel.expectedNextUpdate(),
                isUserIntervalMode = intervalNovel.fetchInterval < 0,
                description = display.description,
                sourceFacts = display.details.factsMarkdown(),
                tags = labelled,
                notes = display.notes,
                descriptionDefaultExpanded = model.isFromSource,
            ),
            chapters = EntryChapterListUiState(
                items = mergeSourceLabels(mergeSources.associate { it.id to it.sourceName })
                    .let { sourceNames -> chapterListEntries.map { it.toNeutralItem(this, sourceNames) } },
                thumbnails = if (showChapterThumbnail) {
                    ChapterThumbnailsUi.of(display.asNovelCover(), chapters.map { it.details })
                } else {
                    null
                },
                missingChapterCount = missingChapterCount,
                showHidden = showHidden,
                hasHiddenChapters = hasHiddenChapters,
                hiddenChapterIds = hiddenChapterIds,
                // Novel sources hardly ever date a chapter, so upstream's "N/A" would land on nearly
                // every row and say nothing.
                undatedChapterDate = UndatedChapterDate.Blank,
                // The arguments the reader's skip-duplicate rule takes (NovelReaderViewModel), over the rows
                // before the filters, as manga's, so a filtered-out copy still marks the one shown.
                duplicates = marks?.let {
                    duplicatesMemo.get(unfilteredRows to duplicateEvidence, it) {
                        unfilteredRows.duplicateMarks(
                            it,
                            evidence = duplicateEvidence,
                            numberOf = { it.chapterNumber },
                            nameOf = { it.name },
                            originOf = { it.scanlator },
                            ownerOf = { it.novelId },
                            urlOf = { it.url },
                            idOf = { it.id },
                            matchOf = { it.match },
                        )
                    }
                },
                volumes = storedRows.mapNotNull { novelChapterVolume(ownerUrl(it.novelId), it.url, it.name) },
            ),
            capabilities = EntryCapabilities(
                novelPageSelector = if (pages.size > 1) {
                    NovelPageSelectorCapability(pages = pages, pageIndex = pageIndex, isPageLoading = isPageLoading)
                } else {
                    null
                },
            ),
            mergeSources = mergeSources,
            selectedSourceId = selectedSourceNovelId,
            hasActiveFilter = chapterFilters.isActive || scanlators.excluded.isNotEmpty(),
            isRefreshing = isRefreshing,
            selection = selection,
            resumeChapterId = resumeChapter?.id,
            hasStarted = hasStarted,
            hasViewedDownloads = downloadFolderOwner != null,
            showChapterNumberOnly = hideChapterTitles,
            webPage = webPage,
            downloadTargets = downloadTargets,
            pageTexts = pageTexts(
                TranslatedSeries.novel(displayNovel.id, displayNovel.source, displayNovel.url),
                SourcedText(display.title, displayNovel.title),
                SourcedText(display.description, displayNovel.description),
                labelled,
                hasOwnTags = display.genre != displayNovel.genre,
            ),
        )
    }

    private fun NovelChapterListEntry.toNeutralItem(
        loaded: NovelDetailsState.Loaded,
        sourceNames: Map<Long, String>,
    ): EntryChapterListItem =
        when (this) {
            is NovelChapterListEntry.Item ->
                chapter.toEntryChapter(
                    sourceNames[chapter.novelId],
                    loaded.marks,
                    loaded.downloadStateOf(chapter.id),
                    numberHinted = chapter.id in loaded.numberHints,
                ).copy(
                    volume = novelChapterVolume(loaded.ownerUrl(chapter.novelId), chapter.url, chapter.name),
                    // Not a library cover, so it is never kept as one
                    thumbnail = chapter.details.thumbnail?.let { picture ->
                        val owner = (loaded.groupNovels + loaded.novel).firstOrNull { it.id == chapter.novelId }
                        owner?.let { NovelCover(picture.url, it.source, isNovelFavorite = false, lastModified = null) }
                    },
                )
            is NovelChapterListEntry.Missing -> EntryChapterListItem.Missing(id = id, count = count)
        }

    // The address of the series that lists the chapter, which a grouped local volume's key is relative to.
    private fun NovelDetailsState.Loaded.ownerUrl(novelId: Long): String? =
        (groupNovels + novel).firstOrNull { it.id == novelId }?.url

    private fun chapterById(id: Long): NovelChapter? =
        (model.state.value as? NovelDetailsState.Loaded)?.chapters?.firstOrNull { it.id == id }

    // --- EntryDetailsBehavior: forward to the model (resolving id -> NovelChapter where needed). ---

    override fun toggleSelection(chapterId: Long, fromLongPress: Boolean, shown: List<Long>) {
        model.toggleSelection(chapterId, fromLongPress, shown)
    }

    override fun selectAll(shown: List<Long>) {
        model.selectAll(shown)
    }
    override fun invertSelection(shown: List<Long>) {
        model.invertSelection(shown)
    }
    override fun clearSelection() {
        model.clearSelection()
    }
    override fun markSelectedRead(read: Boolean) {
        model.markSelectedRead(read)
    }
    override fun bookmarkSelected(bookmark: Boolean) {
        model.bookmarkSelected(bookmark)
    }
    override fun markPreviousRead() {
        model.markPreviousRead()
    }

    override fun runDownloadAction(action: DownloadAction) {
        model.runDownloadAction(action)
    }

    override fun onChapterDownloadAction(chapterId: Long, action: ChapterDownloadAction) {
        chapterById(chapterId)?.let { model.onChapterDownloadAction(it, action) }
    }

    override fun downloadSelected() {
        model.downloadSelected()
    }
    override fun deleteSelected() {
        model.deleteSelected()
    }

    override fun deleteChapters(chapterIds: List<Long>) {
        model.deleteChapters(chapterIds.mapNotNull { chapterById(it) })
    }

    override fun chapterSwipe(chapterId: Long, action: LibraryPreferences.ChapterSwipeAction) {
        chapterById(chapterId)?.let { model.chapterSwipe(it, action) }
    }

    override fun hideSelected() {
        model.hideSelected()
    }

    override fun showChapterNumberDialog() {
        model.showChapterNumberDialog()
    }

    override fun showChapterNumberDialog(chapterId: Long) {
        model.showChapterNumberDialog(chapterId)
    }

    override fun saveChapterNumber(edit: ChapterNumberEdit, number: Double?) {
        model.saveChapterNumber(edit, number)
    }
    override fun unhideSelected() {
        model.unhideSelected()
    }
    override fun toggleShowHidden() {
        model.toggleShowHidden()
    }
    override fun showChangeCategoryDialog() {
        model.showChangeCategoryDialog()
    }
    override fun showCoverDialog(volume: EntryChapterListItem.Volume?) {
        model.showCoverDialog(volume)
    }
    override fun createCoverViewModel(): EntryCoverViewModel<*> = coverArgs().let { (url, source) ->
        coverViewModelFactory.create(novelUrl = url, novelSource = source)
    }

    override fun coverKey(): String = coverArgs().let { (url, source) -> "$url|$source" }

    /** Follows the source chip like manga, so the cover matches the page. Editing is gated by
     *  EntryDetailsScreenState.Loaded.isCoverAnchored instead, since a custom cover must land on the
     *  entry the library renders. */
    private fun coverArgs(): Pair<String, String> {
        val shown = loadedState()?.displayNovel
        return shown?.url.orEmpty() to shown?.source.orEmpty()
    }

    private fun loadedState(): NovelDetailsState.Loaded? = model.state.value as? NovelDetailsState.Loaded

    override fun toggleChapterBlock(chapterIds: List<Long>) = model.toggleBlock(chapterIds)

    override fun markChaptersRead(chapterIds: List<Long>, read: Boolean) = model.markChaptersRead(chapterIds, read)

    override fun copiesOfSelected(withDuplicates: Boolean): suspend () -> List<ChapterCopy> {
        val loaded = loadedState() ?: return { emptyList() }
        val names = mergeSourceLabels(loaded.mergeSources.associate { it.id to it.sourceName })
        val selected = loaded.chapters.filter { it.id in loaded.selection }
        val duplicates = state.value.copiesToAdd(withDuplicates)
        return {
            model.copiesOf(selected, duplicates).map {
                ChapterCopy(it.id, MarkableChapter(it.novelId, it.url), it.name, names[it.novelId], it.scanlator)
            }
        }
    }

    override fun showEditInfoDialog() {
        model.showEditNovelInfoDialog()
    }
    override fun saveInfo(edited: EntryEditInfoUi) {
        model.saveNovelInfo(edited)
    }
    override fun resetInfo() {
        model.resetNovelInfo()
    }
    override suspend fun mergedSourceTags(): List<String>? = model.mergedSourceTags()

    override suspend fun autofillCandidates(): List<Pair<Track, Tracker>> = model.autofillCandidates()

    override suspend fun fetchTrackerMetadata(track: Track, tracker: Tracker): TrackMangaMetadata =
        model.fetchTrackerMetadata(track, tracker)

    override fun toggleFavorite() {
        model.toggleFavorite()
    }
    override fun removeFromLibrary(entryIds: List<Long>) {
        model.removeFromLibrary(entryIds)
    }
    override fun selectSource(entryId: Long?) {
        model.selectSource(entryId)
    }
    override fun showClearDownloadsDialog() {
        model.showClearDownloadsDialog()
    }

    override fun clearDownloads(entryIds: List<Long>) {
        model.clearDownloads(entryIds)
    }

    override fun setFetchInterval(days: Int) {
        model.setFetchInterval(days)
    }

    override fun relinkSeries(folder: String) {
        model.relinkSeries(folder)
    }

    override fun showManageSourcesDialog() {
        model.showManageSourcesDialog()
    }
    override val mergeActions get() = model.mergeActions
    override fun refresh() {
        model.refresh()
    }
}
