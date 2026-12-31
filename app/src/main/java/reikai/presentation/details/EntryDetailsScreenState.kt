package reikai.presentation.details

import androidx.compose.runtime.Immutable
import eu.kanade.tachiyomi.data.download.model.Download
import reikai.domain.download.offersDownload
import reikai.domain.entry.ChapterDetails
import reikai.domain.entry.EntryId
import reikai.domain.merge.DownloadTargets
import reikai.domain.reader.ChapterProgress
import reikai.presentation.components.UndatedChapterDate
import reikai.presentation.selection.ChapterMarks
import reikai.presentation.selection.ChapterSelectionOffers
import reikai.presentation.selection.chapterSelectionOffers
import reikai.translate.PageTexts
import kotlin.time.Instant

/**
 * The neutral details screen state both content types produce, so the shared details UI can render manga
 * and novels without branching on type. Each adapter (the novel one, and the manga one over the live model)
 * maps its own loaded state into [Loaded]. The dialog is not here: each screen maps its own dialog onto
 * the shared EntryDetailsDialog, and renders the dialogs only one type has itself.
 */
sealed interface EntryDetailsScreenState {
    data object Loading : EntryDetailsScreenState

    /** The page's id has no stored row: the entry was deleted after the link to it was made. */
    data object NotFound : EntryDetailsScreenState

    @Immutable
    data class Loaded(
        val entryId: EntryId,
        /** The member the page shows: the selected chip's, else the anchor's own [entryId]. */
        val viewedEntryId: Long,
        /** Header + action row + description data (shared with [entryInfoItems]). */
        val details: EntryDetailsUiState,
        val chapters: EntryChapterListUiState,
        /** Typed per-type slots; each adapter fills only what its type supports. */
        val capabilities: EntryCapabilities,
        /** The grouped sources for the switcher chips (empty or size 1 = not a merged group). */
        val mergeSources: List<EntryMergeSource>,
        /** The active source chip; null = the unified ("All") view. */
        val selectedSourceId: Long?,
        /** Drives the toolbar filter tint; the concrete filter/sort values stay per-type for now. */
        val hasActiveFilter: Boolean,
        val isRefreshing: Boolean,
        /** Selected chapter ids; a row is selected when its id is in here. Empty = not in selection mode. */
        val selection: Set<Long>,
        /** The chapter the resume FAB opens; null hides the FAB. */
        val resumeChapterId: Long?,
        /** At least one chapter is read, so the FAB reads "Resume" rather than "Start". */
        val hasStarted: Boolean,
        /** A viewed member holds files on disk, so Open folder and Clear downloads have something to act
         *  on. Answered by each adapter through [downloadFolderOwner], never from the rows. */
        val hasViewedDownloads: Boolean,
        /** Show each chapter row as "Chapter N" rather than its title (manga display mode / novel hide-titles). */
        val showChapterNumberOnly: Boolean,
        /** The viewed member's page, which each model resolves off the render path; null hides the web actions. */
        val webPage: EntryWebPage?,
        /** The copy each row's download fetches, which the All view moves off a member whose source is gone. */
        val downloadTargets: DownloadTargets,
        /** The list as shown, built with this state ([withVolumeViews]); empty until the adapter's inputs fill it. */
        val volumeViews: DetailsVolumeViews = DetailsVolumeViews(),
        /** What of [details]' texts can be translated, each adapter's to say, as only it knows what the user wrote. */
        val pageTexts: PageTexts? = null,
        /** The page's translation, laid over it by [withTranslation]. */
        val translation: DetailsPageShown = DetailsPageShown(),
    ) : EntryDetailsScreenState {
        val selectionMode: Boolean get() = selection.isNotEmpty()
        val isMerged: Boolean get() = mergeSources.size > 1

        /** A local series of its own, not one source of a merge, whose files it can move and rename. */
        val ownsLocalFiles: Boolean get() = details.header.sourceState == EntrySourceState.Local && !isMerged

        /** Downloads go through the viewed member's own source, so only an installed one gates them on. */
        val chaptersDownloadable: Boolean get() = details.header.sourceState == EntrySourceState.Installed

        /** Chapter text to search or count is on the device: downloads, or a local series' own files. */
        val textOnDevice: Boolean
            get() = details.header.sourceState == EntrySourceState.Local || (chaptersDownloadable && hasViewedDownloads)

        /**
         * Whether a chapter row in [downloadState] draws its download indicator and takes a download swipe.
         * A missing source can start nothing, and neither can a merged row no installed source holds, so a
         * row with nothing on disk or queued offers neither, where Mihon draws an indicator that does
         * nothing. A local row keeps Mihon's disabled one.
         */
        fun rowOffersDownload(chapterId: Long, downloadState: Download.State): Boolean =
            downloadTargets.offersDownload(chapterId, downloadState) {
                details.header.sourceState != EntrySourceState.Missing
            }

        /** The selected chapter rows, in list order. */
        val selectedChapters: List<EntryChapterListItem.Chapter>
            get() = chapters.items.filterIsInstance<EntryChapterListItem.Chapter>().filter { it.id in selection }

        /** What the bulk bar offers for [selectedChapters]: a row that draws no download control adds no Download. */
        val selectionOffers: ChapterSelectionOffers
            get() = selectedChapters.let { rows ->
                chapterSelectionOffers(
                    rows,
                    rows.map { row -> row.downloadState.takeIf { rowOffersDownload(row.id, it) } },
                )
            }

        /** A custom cover lands on the entry the library renders, so only the anchor's may be edited. */
        val isCoverAnchored: Boolean get() = viewedEntryId == entryId.rawId
    }
}

/** What the viewed member's source is: the header warns on [Missing], and only [Installed] downloads. */
enum class EntrySourceState {
    Installed,

    /** A local source, whose files are the series itself: nothing to download, and nothing to browse. */
    Local,

    /** Uninstalled: a manga stub source, or a novel whose plugin or extension is gone. */
    Missing,
}

/** One grouped source in the merge switcher chips + manage-sources dialog. [id] is the member
 *  entry's id, not a source id. */
@Immutable
data class EntryMergeSource(val id: Long, val sourceName: String)

/**
 * The chapter region: the rendered rows (chapters interleaved with "N missing" separators) plus the
 * hidden-chapter view. Mirrors the novel's existing shape (type only), so the mapping is a rename, not a reshape.
 */
@Immutable
data class EntryChapterListUiState(
    val items: List<EntryChapterListItem>,
    /** Total missing chapters across the visible list; drives the header warning when > 0. */
    val missingChapterCount: Int,
    /** True while hidden chapters are temporarily shown (dimmed). */
    val showHidden: Boolean,
    /** Any chapter is hidden; gates the "Show hidden chapters" toolbar toggle. */
    val hasHiddenChapters: Boolean,
    /** Ids of displayed rows that are hidden (non-empty only when [showHidden]); drives dimming and
     *  whether the selection offers Hide vs Unhide. */
    val hiddenChapterIds: Set<Long>,
    /** How a chapter the source dated nothing reads; see [UndatedChapterDate]. */
    val undatedChapterDate: UndatedChapterDate,
    /** What the reader's skip-duplicate rule folds and the user's own marks on it; null unless both that
     *  rule and "Show duplicate chapters the reader skips" are on. */
    val duplicates: DuplicateMarks? = null,
    /** A local series' volumes over every chapter the viewed list holds before its filters, in list
     *  order, so the volume dialogs reach a volume the filter hides ([inVolumes]). */
    val volumes: List<ChapterVolume> = emptyList(),
    /** How each row draws its picture; null while the series shows none. */
    val thumbnails: ChapterThumbnailsUi? = null,
)

/**
 * The chapter pictures of one list. A chapter without its own draws [cover], and all share the [ratio] most of them
 * have, so the titles line up (mihon 2cf5477dd).
 */
@Immutable
data class ChapterThumbnailsUi(val cover: Any, val ratio: Float) {
    companion object {
        fun of(cover: Any, chapters: List<ChapterDetails>): ChapterThumbnailsUi {
            val ratios = chapters.mapNotNull { it.thumbnail?.aspectRatio }.sorted()
            return ChapterThumbnailsUi(cover, ratios.getOrNull(ratios.size / 2)?.coerceIn(0.5, 2.0)?.toFloat() ?: 1f)
        }
    }
}

/**
 * One row in the neutral chapter list: a chapter or a "N missing chapters" separator. The neutral twin of
 * the manga `ChapterList.Item` / `ChapterList.MissingCount` and the novel [reikai.domain.novel.NovelChapterListEntry],
 * type only.
 */
sealed interface EntryChapterListItem {
    @Immutable
    data class Chapter(
        val id: Long,
        val name: String,
        /** The row's one subtitle line, as the reader's chapter list does it: in a merged group the
         *  source leads, then the chapter's scanlator. Null when there is neither. */
        val subtitle: String?,
        override val read: Boolean,
        override val bookmark: Boolean,
        val dateUpload: Instant?,
        val chapterNumber: Double,
        /** Where reading stopped, in the engine's own unit; null once read. */
        override val progress: ChapterProgress?,
        /** Resolved download state (queue state, else disk membership); the adapter does the resolution. */
        val downloadState: Download.State,
        /** The number is out of line with its source's list ([reikai.domain.chapter.ChapterNumberHint]). */
        val numberHinted: Boolean,
        /** The volume of a local series split into volumes; null elsewhere. */
        val volume: ChapterVolume? = null,
        /** Its name translated once the chapter is translated whole into the reading language, blank when its name
         *  was not; null while it is not. */
        val translatedName: String? = null,
        /** Its name translated by itself, with the list or before its chapter; it marks nothing as translated. */
        val listName: String? = null,
        /** The Coil model of the picture its source gives the chapter, null where it gives none. */
        val thumbnail: Any? = null,
    ) : EntryChapterListItem, ChapterMarks {
        /** The name its row shows: translated where one is kept, never what is searched, shared or saved. */
        val shownName: String get() = listName ?: translatedName?.takeIf { it.isNotBlank() } ?: name
    }

    @Immutable
    data class Missing(val id: String, val count: Int) : EntryChapterListItem

    /** The header over one volume of a local series split into volumes ([inVolumes]). */
    @Immutable
    data class Volume(
        val series: String,
        val key: String,
        val label: VolumeLabel,
        val chapterIds: List<Long>,
        val readCount: Int,
        // 0, or 1 and up for each later volume showing the same label, which then reads "Vol. 3 (2)".
        val duplicate: Int = 0,
    ) : EntryChapterListItem
}

/**
 * Per-type capability payloads for the details screen: typed slots, never nullable soup, each content type
 * filling only what it supports. The novel adapter fills [novelPageSelector]; the manga adapter fills the
 * three manga slots. E-Hentai account and scanlator filter are deliberately not slots here: the EH backup
 * lives inside the favourite toggle (already on the behaviour), and scanlator filtering is a filter-sheet
 * concern that stays per-type until the settings sheet unifies, so neither carries a display payload yet.
 * Adding a slot later is additive, not a breaking change to the shared spine.
 */
@Immutable
data class EntryCapabilities(
    val novelPageSelector: NovelPageSelectorCapability? = null,
    // Manga-only. Their payload types are defined with MangaEntryAdapter (they carry manga-engine types),
    // keeping this shared file free of manga-package imports. Null for novels.
    val mangaPagePreviews: MangaPagePreviewsCapability? = null,
    val mangaRelatedCarousel: MangaRelatedCarouselCapability? = null,
    // Non-null for every manga (novels have no namespaced tags/gallery), carrying the inputs for the
    // grouped tag chips + the gallery-info card; both render nothing for a normal (non-adult) manga.
    val mangaGallery: MangaGalleryCapability? = null,
    /** The merged source whose chapter numbers may not match the others', to warn about by name. Null for novels,
     *  which pair on titles before numbers. */
    val mismatchedSourceName: String? = null,
)

/**
 * A paged novel source's page/volume selector. Not a downstream toggle: the page index is a live input to
 * the chapter flow, so the shared layer exposes the seam (the current index plus the page keys), and the
 * screen's page selector sheet calls the novel model to re-run the chapter pipeline. Null for manga and
 * for single-page novels.
 */
@Immutable
data class NovelPageSelectorCapability(
    val pages: List<String>,
    val pageIndex: Int,
    val isPageLoading: Boolean,
)
