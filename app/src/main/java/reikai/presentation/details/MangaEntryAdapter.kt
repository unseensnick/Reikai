package reikai.presentation.details

import androidx.compose.runtime.Immutable
import androidx.lifecycle.viewModelScope
import eu.kanade.presentation.manga.DownloadAction
import eu.kanade.presentation.manga.components.ChapterDownloadAction
import eu.kanade.presentation.manga.components.SearchMetadataChips
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.model.TrackMangaMetadata
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.MetadataSource
import eu.kanade.tachiyomi.ui.manga.ChapterList
import eu.kanade.tachiyomi.ui.manga.MangaViewModel
import eu.kanade.tachiyomi.ui.manga.PagePreviewState
import exh.metadata.metadata.RaisedSearchMetadata
import exh.source.getMainSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import reikai.domain.chapter.ChapterNumberEdit
import reikai.domain.chapter.ChapterNumberHint
import reikai.domain.entry.EntryId
import reikai.domain.entry.knownTitles
import reikai.domain.entry.seriesAltTitles
import reikai.domain.library.LabelledTag
import reikai.domain.library.StoredType
import reikai.domain.library.TagAliases
import reikai.domain.library.labelledTags
import reikai.domain.library.tagKey
import reikai.domain.merge.coverFallbacks
import reikai.domain.reader.ChapterProgress
import reikai.presentation.components.DownloadProgress
import reikai.presentation.components.UndatedChapterDate
import reikai.presentation.components.chapterSubtitle
import reikai.presentation.components.mergeSourceLabels
import reikai.presentation.components.progressWhileUnread
import reikai.presentation.selection.EntrySelection
import reikai.translate.TranslatedSeries
import reikai.translate.page.translatedChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaCover
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.track.model.Track
import tachiyomi.source.local.isLocal

/**
 * Adapts the live [MangaViewModel] to the neutral [EntryDetailsBehavior]. Mihon's model stays
 * upstream-tracked and is never made to implement a Reikai interface, so every shape mismatch
 * reconciles HERE: this maps its state to [EntryDetailsScreenState] and forwards neutral actions to
 * the model's own methods. Symmetric with [NovelEntryAdapter], so one shared `EntryDetailsContent`
 * drives both types; manga-only actions stay off the shared interface.
 */
class MangaEntryAdapter(
    private val model: MangaViewModel,
    private val coverViewModelFactory: MangaEntryCoverViewModel.Factory,
    override val duplicateMarking: DuplicateMarking,
    override val volumePicking: VolumePicking,
    tagAliases: Flow<TagAliases>,
    finished: FinishedOf = { flowOf(emptyMap()) },
    translations: DetailsPageTranslations? = null,
) : EntryDetailsBehavior {

    private val duplicatesMemo = DuplicateMarksMemo<Chapter>()

    private val volumeInputs = DetailsVolumeInputs(volumePicking, StoredType.MANGA)

    // Each row to its chapter under its own member of a merged series, where its translations are kept: for a row
    // a reader opens as another source's copy, that copy, which the queue translates
    private val translated = model.state.map { state ->
        val loaded = state as? MangaViewModel.State.Success ?: return@map emptyList()
        val owners = loaded.chapterOwners()
        loaded.chapters.mapNotNull { item ->
            val chapter = loaded.copiesElsewhere[item.chapter.id] ?: item.chapter
            owners[chapter.mangaId]?.let { item.chapter.id to translatedChapter(it, chapter) }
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

    override fun downloadProgress(chapterId: Long) = DownloadProgress.Live { model.getDownloadProgress(chapterId) }

    private fun MangaViewModel.State.toNeutral(marks: CopyMarks?, aliases: TagAliases): EntryDetailsScreenState =
        when (this) {
            MangaViewModel.State.Loading -> EntryDetailsScreenState.Loading
            MangaViewModel.State.NotFound -> EntryDetailsScreenState.NotFound
            is MangaViewModel.State.Success -> toNeutralLoaded(marks, aliases)
        }

    private fun MangaViewModel.State.Success.toNeutralLoaded(
        marks: CopyMarks?,
        aliases: TagAliases,
    ): EntryDetailsScreenState.Loaded {
        // Header, description, tags and the gallery chips all read this one entry; actions keep the raw `manga`.
        val shown = shownManga(manga, siblingChip(), customInfo, chipCustomInfo)
        val tags = shownTags(
            wholeGroup = headerNamesWholeGroup(mergeSources.size, selectedSourceMangaId),
            shown = shown.genre,
            custom = customInfo?.genre,
            anchor = manga.genre,
            members = mergedMangaById.values.map { it.genre },
        )
        val gallery = MangaGalleryCapability(
            sourceId = shownSource.id,
            rawGenre = shown.genre,
            otherTags = tagsBeyond(tags, shown.genre),
            metadata = galleryMetadata,
            tagQuery = shownSource.getMainSource<MetadataSource<*, *>>()?.let { it::tagSearchQuery },
        )
        // A gallery's tags are its source's exact namespaced ones, which aliases and labels never touch.
        val labelled = if (gallery.chips() != null) {
            tags?.map { LabelledTag(it, it) }
        } else {
            tags?.let { labelledTags(it, aliases) }
        }
        // The inline carousel shows only for inline placement; in-menu still loads the pool, just hides it.
        val showInlineRelated = !model.recommendationsInMenu && (relatedLoading || relatedItems.isNotEmpty())
        return EntryDetailsScreenState.Loaded(
            entryId = EntryId.Manga(manga.id),
            viewedEntryId = shownManga.id,
            details = EntryDetailsUiState(
                header = shown.toEntryHeader(
                    sourceName = model.headerSourceName(this),
                    sourceState = servingSource.entrySourceState(),
                    sourceQuery = model.headerSourceQuery(this),
                    // Only the All view stands for the group; a chip shows its own source's cover.
                    coverFallbacks = if (headerNamesWholeGroup(mergeSources.size, selectedSourceMangaId)) {
                        coverFallbacks(manga.id, mergedMangaById.values.toList()) { it.id }
                    } else {
                        emptyList()
                    },
                    altTitles = seriesAltTitles(
                        shown.title,
                        altTitleMembers(
                            mergeSources.size,
                            selectedSourceMangaId,
                            mergedMangaById.values.toList(),
                            shownManga,
                        ).knownTitles({ it.title }, { it.details }),
                        customInfo?.altTitles.orEmpty(),
                    ),
                ),
                favorite = manga.favorite,
                trackingCount = trackingCount,
                hasLoggedInTrackers = hasLoggedInTrackers,
                nextUpdate = intervalManga.expectedNextUpdate,
                isUserIntervalMode = intervalManga.fetchInterval < 0,
                description = shown.description,
                sourceFacts = shown.details.factsMarkdown(),
                tags = labelled,
                notes = shown.notes,
                // Expand by default for EH/EXH galleries (tags are the content, no description).
                descriptionDefaultExpanded = isFromSource || isMetadataSource,
            ),
            chapters = EntryChapterListUiState(
                items = chapterSourceNames().let { names ->
                    val owners = chapterOwners()
                    chapterListItems.map { it.toNeutralItem(names, owners, numberHints) }
                },
                thumbnails = if (manga.showChapterThumbnail) {
                    ChapterThumbnailsUi.of(
                        shown,
                        chapterListItems.mapNotNull {
                            (it as? ChapterList.Item)?.chapter?.details
                        },
                    )
                } else {
                    null
                },
                missingChapterCount = missingChapterCount,
                showHidden = showHidden,
                hasHiddenChapters = hasHiddenChapters,
                hiddenChapterIds = hiddenChapterIds,
                undatedChapterDate = UndatedChapterDate.NotApplicable,
                // The arguments the reader's skip-duplicate rule takes (ReaderViewModel.navigable)
                duplicates = marks?.let {
                    val rows = chapters.map { item -> item.chapter }
                    duplicatesMemo.get(rows to duplicateEvidence, it) {
                        rows.duplicateMarks(
                            it,
                            evidence = duplicateEvidence,
                            numberOf = { it.chapterNumber },
                            nameOf = { it.name },
                            originOf = { it.scanlator },
                            ownerOf = { it.mangaId },
                            urlOf = { it.url },
                            idOf = { it.id },
                            matchOf = { it.match },
                        )
                    }
                },
                // Before hiding and filters, as the novel's stored rows, so a volume the list hides keeps its chip.
                volumes = chapterOwners().let { owners ->
                    storedChapters.mapNotNull { mangaChapterVolume(owners[it.mangaId], it.url, it.name) }
                },
            ),
            capabilities = EntryCapabilities(
                mangaPagePreviews = if (pagePreviewsState !is PagePreviewState.Unused && previewsRowCount > 0) {
                    MangaPagePreviewsCapability(state = pagePreviewsState, rowCount = previewsRowCount)
                } else {
                    null
                },
                mangaRelatedCarousel = if (showInlineRelated) {
                    MangaRelatedCarouselCapability(relatedItems, relatedTotalCount, relatedLoading)
                } else {
                    null
                },
                // Always present for manga: the chips render from a namespaced genre even before the
                // metadata object loads, and return nothing for a normal manga.
                mangaGallery = gallery,
                mismatchedSourceName = mismatchedSource?.let { chapterSourceNames()[it.id] },
            ),
            mergeSources = mergeSources,
            selectedSourceId = selectedSourceMangaId,
            hasActiveFilter = filterActive,
            isRefreshing = isRefreshingData,
            selection = visibleSelection(),
            resumeChapterId = model.getNextUnreadChapter()?.id,
            hasStarted = chapters.any { it.isRead },
            hasViewedDownloads = downloadFolderOwner != null,
            showChapterNumberOnly = manga.displayMode == Manga.CHAPTER_DISPLAY_NUMBER,
            // Resolved by the model: asking the extension here would run on every tick and blink the
            // WebView button whenever the adapter is rebuilt.
            webPage = webPage,
            downloadTargets = downloadTargets,
            pageTexts = pageTexts(
                TranslatedSeries.manga(shownManga.id, shownManga.source, shownManga.url),
                SourcedText(shown.title, shownManga.title),
                SourcedText(shown.description, shownManga.description),
                // A gallery's chips show its namespaced tags in place of these
                labelled.takeIf { gallery.chips() == null },
                hasOwnTags = shown.genre != shownManga.genre,
            ),
        )
    }

    private fun MangaViewModel.State.Success.chapterOwners(): Map<Long, Manga> =
        mergedMangaById + (manga.id to manga)

    private fun MangaViewModel.State.Success.chapterSourceNames(): Map<Long, String> =
        mergeSourceLabels(mergeSources.associate { it.id to it.sourceName })

    private fun ChapterList.toNeutralItem(
        sourceNames: Map<Long, String>,
        owners: Map<Long, Manga>,
        numberHints: Map<Long, ChapterNumberHint.Hint>,
    ): EntryChapterListItem = when (this) {
        is ChapterList.Item -> toEntryChapter(sourceNames[chapter.mangaId], numberHinted = id in numberHints).copy(
            volume = mangaChapterVolume(owners[chapter.mangaId], chapter.url, chapter.name),
            // Not a library cover, so it is never kept as one
            thumbnail = chapter.details.thumbnail?.let { picture ->
                owners[chapter.mangaId]?.let { MangaCover(-1L, it.source, false, picture.url, null) }
            },
        )
        is ChapterList.MissingCount -> EntryChapterListItem.Missing(id = id, count = count)
    }

    private fun successState(): MangaViewModel.State.Success? =
        model.state.value as? MangaViewModel.State.Success

    private fun itemById(id: Long): ChapterList.Item? =
        successState()?.chapters?.firstOrNull { it.id == id }

    private fun chapterById(id: Long): Chapter? = itemById(id)?.chapter

    // One pass over the list, where a lookup per id would walk it once for each.
    private fun chaptersByIds(ids: List<Long>): List<Chapter> {
        val wanted = ids.toSet()
        return successState()?.chapters.orEmpty().filter { it.id in wanted }.map { it.chapter }
    }

    // The model marks only the filtered rows on screen selected, never the full chapter list behind them.
    private fun MangaViewModel.State.Success.visibleSelection(): Set<Long> =
        chapters.filter { it.selected }.mapTo(HashSet()) { it.id }

    // From the live selection, as novels read theirs: the state's flags lag a cleared selection, so a second
    // tap of a verb would act on rows the first already took.
    private fun selectedItems(): List<ChapterList.Item> = model.selectedChapterRows()

    private fun selectedChapters(): List<Chapter> = selectedItems().map { it.chapter }

    override fun copiesOfSelected(withDuplicates: Boolean): suspend () -> List<ChapterCopy> {
        val names = successState()?.chapterSourceNames().orEmpty()
        val selected = selectedChapters()
        val duplicates = state.value.copiesToAdd(withDuplicates)
        return {
            model.copiesOf(selected, duplicates).map {
                ChapterCopy(it.id, MarkableChapter(it.mangaId, it.url), it.name, names[it.mangaId], it.scanlator)
            }
        }
    }

    override fun toggleChapterBlock(chapterIds: List<Long>) {
        val shown = successState()?.processedChapters?.map { it.id } ?: return
        model.toggleBlock(chapterIds, visible = shown)
    }

    override fun markChaptersRead(chapterIds: List<Long>, read: Boolean) {
        model.markChaptersRead(chaptersByIds(chapterIds), read)
    }

    // --- EntryDetailsBehavior: forward to the model (reconciling neutral ids -> the model's shapes). ---

    override fun toggleSelection(chapterId: Long, fromLongPress: Boolean, shown: List<Long>) {
        val item = itemById(chapterId) ?: return
        model.toggleSelection(item, fromLongPress, shown)
    }

    override fun selectAll(shown: List<Long>) {
        model.selectAll(shown)
    }
    override fun invertSelection(shown: List<Long>) {
        model.invertSelection(shown)
    }
    override fun clearSelection() {
        model.toggleAllSelection(false)
    }

    override fun markSelectedRead(read: Boolean) {
        model.markChaptersRead(selectedChapters(), read)
    }
    override fun bookmarkSelected(bookmark: Boolean) {
        model.bookmarkChapters(selectedChapters(), bookmark)
    }

    override fun markPreviousRead() {
        // The manga engine marks everything before a single pointer chapter as read; the pointer is the
        // selected chapter, matching the manga UI's own wiring.
        selectedItems().firstOrNull()?.let { model.markPreviousChapterRead(it.chapter) }
    }

    override fun runDownloadAction(action: DownloadAction) {
        model.runDownloadAction(action)
    }

    override fun onChapterDownloadAction(chapterId: Long, action: ChapterDownloadAction) {
        itemById(chapterId)?.let { model.runChapterDownloadActions(listOf(it), action) }
    }

    override fun downloadSelected() {
        val items = selectedItems()
        if (items.isNotEmpty()) model.runChapterDownloadActions(items, ChapterDownloadAction.START)
    }

    override fun deleteSelected() {
        model.showDeleteChapterDialog(selectedChapters())
    }

    override fun deleteChapters(chapterIds: List<Long>) {
        model.toggleAllSelection(false)
        model.deleteChapters(chapterIds.mapNotNull { chapterById(it) })
    }

    override fun chapterSwipe(chapterId: Long, action: LibraryPreferences.ChapterSwipeAction) {
        itemById(chapterId)?.let { model.chapterSwipe(it, action) }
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
    override fun createCoverViewModel(): EntryCoverViewModel<*> =
        coverViewModelFactory.create(shownCover()?.id ?: 0L)

    override fun coverKey(): String = (shownCover()?.id ?: 0L).toString()

    /** The selected chip's entry when it is not the anchor's own; null on the unified view. */
    private fun MangaViewModel.State.Success.siblingChip(): Manga? = mergeDisplayManga?.takeIf { it.id != manga.id }

    private fun shownCover(): Manga? = successState()?.shownManga
    override fun showEditInfoDialog() {
        model.showEditMangaInfoDialog()
    }
    override fun saveInfo(edited: EntryEditInfoUi) {
        val manga = successState()?.manga ?: return
        model.saveMangaInfo(manga, edited)
    }
    override fun resetInfo() {
        val manga = successState()?.manga ?: return
        model.resetMangaInfo(manga)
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
        val manga = successState()?.intervalManga ?: return
        model.setFetchInterval(manga, days)
    }

    override fun relinkSeries(folder: String) {
        model.relinkSeries(folder)
    }

    override fun showManageSourcesDialog() {
        model.showManageSourcesDialog()
    }
    override fun dismissMismatchedSource() = model.dismissMismatchedSource()
    override val mergeActions get() = model.mergeActions

    override fun refresh() {
        model.fetchAllFromSource()
    }
}

/** How the page classifies the manga source it shows: local first, since a local source is never a stub. */
internal fun Source.entrySourceState(): EntrySourceState = when {
    isLocal() -> EntrySourceState.Local
    this is StubSource -> EntrySourceState.Missing
    else -> EntrySourceState.Installed
}

/** Manga page-preview thumbnails (adult sources). Filled only when the source actually supplies previews. */
@Immutable
data class MangaPagePreviewsCapability(
    val state: PagePreviewState,
    val rowCount: Int,
)

/** The related-manga (recommendations) carousel. Filled while loading or once candidates resolve. */
@Immutable
data class MangaRelatedCarouselCapability(
    val items: List<MangaViewModel.RelatedMangaItem>,
    val totalCount: Int,
    val isLoading: Boolean,
)

/**
 * A manga's namespaced-tag + gallery inputs. Present for every manga; the grouped tag chips build from
 * [rawGenre] (an adult source stores genre as "namespace:tag") even before [metadata] loads, and the
 * gallery-info card renders only once [metadata] is non-null. Both produce nothing for a normal manga.
 * [tagQuery] is the viewed metadata source's own tag grammar, null for any other source. [otherTags]
 * are the series' tags [rawGenre] lacks, kept out of it, since the grouped chips need every tag namespaced.
 */
@Immutable
data class MangaGalleryCapability(
    val sourceId: Long,
    val rawGenre: List<String>?,
    val metadata: RaisedSearchMetadata?,
    val tagQuery: ((namespace: String, tag: String) -> String)?,
    val otherTags: List<String>,
) {
    fun chips(): SearchMetadataChips? = SearchMetadataChips(metadata, sourceId, rawGenre, tagQuery, otherTags)
}

/**
 * The page's [tags] the viewed entry's [own] lack: under All, the other sources' tags, which a gallery's
 * grouped chips (built from its own namespaced tags) cannot carry, so they show in a row of their own.
 */
private fun tagsBeyond(tags: List<String>?, own: List<String>?): List<String> {
    val owned = own.orEmpty().mapTo(HashSet(), ::tagKey)
    return tags.orEmpty().filterNot { tagKey(it) in owned }
}

/** A details row for a manga chapter, read and bookmarked as the merge group answers for it. */
internal fun ChapterList.Item.toEntryChapter(sourceName: String?, numberHinted: Boolean) = EntryChapterListItem.Chapter(
    id = chapter.id,
    name = chapter.name,
    subtitle = chapterSubtitle(sourceName, chapter.scanlator, chapter.details, chapter.match.language),
    read = isRead,
    bookmark = isBookmarked,
    dateUpload = chapter.dateUpload,
    chapterNumber = chapter.chapterNumber,
    progress = progressWhileUnread(ChapterProgress.Pages(chapter.lastPageRead, chapter.pageCount), isRead),
    downloadState = downloadState,
    numberHinted = numberHinted,
)
