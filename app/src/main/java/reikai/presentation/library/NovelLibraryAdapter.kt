package reikai.presentation.library

import android.content.Context
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import eu.kanade.presentation.manga.DownloadAction
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.ui.library.LibraryItem
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.WhileSubscribed
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import mihon.core.metro.AppCoroutineScope
import reikai.data.novel.update.NovelUpdateWorker
import reikai.domain.category.GetNovelCategories
import reikai.domain.entry.EntryId
import reikai.domain.library.ContentType
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.merge.groupedSourceIdsOf
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.track.toUiTrack
import reikai.novel.source.NovelSourceManager
import reikai.novel.translate.TranslationActions
import reikai.presentation.library.novels.NovelLibraryViewModel
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.library.service.LibraryPreferences
import kotlin.time.Duration.Companion.seconds

/**
 * Adapts the Reikai [NovelLibraryViewModel] to the neutral [LibraryBehavior], the novel twin of
 * [MangaLibraryAdapter], pinned by [LibraryProvider]. Maps the novel state into [LibraryScreenState] and
 * reconciles the per-type action shapes here (a neutral [EntryId] set narrows to the novel model's raw
 * ids), never in the model.
 */
@AssistedInject
class NovelLibraryAdapter(
    // Assisted: the model belongs to the tab that is composing, so only the call site has it.
    @Assisted private val model: NovelLibraryViewModel,
    private val getNovelCategories: GetNovelCategories,
    private val categoryRepository: CategoryRepository,
    private val context: Context,
    private val libraryPreferences: LibraryPreferences,
    private val reikaiLibraryPreferences: ReikaiLibraryPreferences,
    private val trackerManager: TrackerManager,
    private val novelSourceManager: NovelSourceManager,
    private val novelPreferences: NovelPreferences,
    private val translationActions: TranslationActions,
    // Queuing and deleting outlive the library screen, as its other writes do
    @AppCoroutineScope private val appScope: CoroutineScope,
) : LibraryProvider {

    @AssistedFactory
    fun interface Factory {
        fun create(model: NovelLibraryViewModel): NovelLibraryAdapter
    }

    override val contentType = ContentType.NOVELS

    override val translation = object : LibraryTranslation {
        override val billingEngine get() = translationActions.billingEngine
        override val isOn get() = translationActions.isOn
        override val translates get() = translationActions.hasEngine

        // A merged series' members share its chapters and its translation switch
        private fun members(entries: Set<EntryId>) = model.state.value.memberIdsFor(entries.ownIds())

        // Counted over each series' own list, so a merged series counts a chapter its sources share once
        override suspend fun counts(entries: Set<EntryId>) = translationActions.chaptersOf(entries.ownIds())
            .let { TranslateCounts(it.downloaded.size, it.notDownloaded.size) }

        override fun translate(entries: Set<EntryId>, all: Boolean, onQueued: (Int) -> Unit) {
            val ids = members(entries)
            appScope.launch {
                val split = translationActions.chaptersOf(entries.ownIds())
                val picked = if (all) split.downloaded + split.notDownloaded else split.downloaded
                onQueued(translationActions.translate(picked, ids))
            }
        }

        override fun deleteTranslations(entries: Set<EntryId>) {
            val ids = members(entries)
            appScope.launch { val _ = translationActions.deleteAll(ids) }
        }
    }

    // The custom-interval axis follows the novel smart-update restrictions, as manga's follows its own.
    override val settings: LibraryProviderSettings by lazy {
        libraryProviderSettings(
            model.viewModelScope,
            novelPreferences.novelUpdateRestrictions(),
            getNovelCategories.subscribe(),
            libraryPreferences,
            reikaiLibraryPreferences,
        )
    }

    // Shared while subscribed, not eagerly: an eager share here is a permanent subscriber on the model,
    // which would hold its subscriber gate open for the model's whole life, so its database updates would
    // never pause while the tab is hidden. The tab collects both adapters at once, so the inactive content
    // type still stays warm for an instant chip swap.
    override val state: StateFlow<LibraryScreenState> =
        model.state
            .map { it.toNeutral() }
            .stateIn(
                model.viewModelScope,
                SharingStarted.WhileSubscribed(5.seconds),
                model.state.value.toNeutral(),
            )

    // The split point: filtered but pre-grouping, pre-sort (State.favorites).
    override val rows: Flow<List<LibraryItem>?> =
        model.state.loadedRows({ it.isLoading }) { it.favorites }

    override val trackKey: Flow<Any?> =
        model.state.map { Triple(it.tracks, it.tracksByRep, it.loggedInTrackerIds) }.distinctUntilChanged()

    override val updating: Flow<Boolean> = NovelUpdateWorker.isRunningFlow(context)

    override fun trackerMeans(): Map<Long, Double> {
        val state = model.state.value
        val trackers = trackerManager.getAll(state.loggedInTrackerIds).associateBy { it.id }
        val membersByRow = state.favorites.associate { it.id to it.memberIds() }
        return libraryTrackerMeans(
            membersByRow,
            state.tracks.mapValues { (_, t) ->
                t.map { it.toUiTrack() }
            },
            trackers,
        )
    }

    override fun overlaid(item: LibraryItem): LibraryItem = model.state.value.withOverlay(item)

    override fun seriesTagRows(): List<SeriesTagRow> = model.state.value.seriesTagRows()

    override suspend fun dynamicGroupingFeed(groupType: Int): DynamicGroupingFeed {
        val state = model.state.value
        // Resolved once per source: a library holds far more novels than sources.
        val names = HashMap<String, String>()
        return libraryDynamicGroupingFeed(
            rows = state.favorites,
            groupType = groupType,
            // The slug is the encoded disambiguator; the name is the label.
            sourceKey = { row -> state.novelById[row.id]?.novel?.source.orEmpty() },
            sourceOf = { key ->
                key.takeUnless { it.isEmpty() }?.let { names.getOrPut(it) { novelSourceManager.nameOf(it) } to it }
            },
            groupTracks = { row -> state.tracksByRep[row.id].orEmpty() },
            loggedInTrackerIds = state.loggedInTrackerIds,
            trackerManager = trackerManager,
            context = context,
        )
    }

    private fun NovelLibraryViewModel.State.toNeutral() = LibraryScreenState(
        isLoading = isLoading,
        isLibraryEmpty = isLibraryEmpty,
        searchQuery = searchQuery,
        hasActiveFilters = hasActiveFilters,
        overlayKey = overlayKey,
        showContinueButton = showContinueButton,
    )

    override fun search(query: String?) {
        model.search(query)
    }

    override suspend fun refresh(category: Category?) = NovelUpdateWorker.startNow(context.workManager, category)

    // Each verb takes the neutral selection and hands the model only the raw ids of its own content
    // type, so a mixed selection never reaches a provider that cannot act on it.
    private fun Set<EntryId>.ownIds() = filterIsInstance<EntryId.Novel>().map { it.rawId }

    override fun markReadSelection(entries: Set<EntryId>, read: Boolean) {
        model.markReadSelection(entries.ownIds(), read)
    }
    override fun performDownloadAction(entries: Set<EntryId>, action: DownloadAction) {
        model.performDownloadAction(entries.ownIds(), action)
    }
    override fun mergeSelection(entries: Set<EntryId>) {
        model.mergeSelection(entries.ownIds())
    }
    override fun unmergeSelection(entries: Set<EntryId>) {
        model.unmergeSelection(entries.ownIds())
    }

    // The model expands merge groups itself for categories; delete expands only on request.
    override fun setCategories(
        entries: Set<EntryId>,
        addCategories: List<Long>,
        removeCategories: List<Long>,
    ) {
        model.setNovelCategories(entries.ownIds(), addCategories, removeCategories)
    }

    override fun deleteEntries(
        entries: Set<EntryId>,
        deleteFromLibrary: Boolean,
        deleteDownloads: Boolean,
        removeGroupedSources: Boolean,
    ) {
        model.removeNovels(entries.ownIds(), deleteFromLibrary, deleteDownloads, removeGroupedSources)
    }

    override fun containsMerged(entries: Set<EntryId>) =
        model.state.value.containsMerged(entries.ownIds())

    override fun containsLocal(entries: Set<EntryId>) = model.state.value.containsLocal(entries.ownIds())

    override fun groupedSourceCount(entries: Set<EntryId>): Int {
        val state = model.state.value
        return groupedSourceIdsOf(entries.ownIds()) { state.memberIdsFor(listOf(it)) }.size
    }

    override suspend fun assignableCategories() =
        getNovelCategories.await().filterNot { it.isSystemCategory }

    override suspend fun categoryIdsFor(entries: Set<EntryId>): List<Set<Long>> {
        val ids = model.state.value.memberIdsFor(entries.ownIds())
        val byId = categoryRepository.getCategoriesByNovelIds(ids)
        return ids.map { id -> byId[id].orEmpty().mapTo(mutableSetOf()) { it.id } }
    }
}
