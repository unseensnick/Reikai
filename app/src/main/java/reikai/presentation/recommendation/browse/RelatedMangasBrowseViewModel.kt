package reikai.presentation.recommendation.browse

import android.content.Context
import androidx.compose.material3.SnackbarHostState
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mihon.core.metro.AppCoroutineScope
import reikai.domain.entry.withCustomInfo
import reikai.domain.recommendation.PrepareRecommendationAssembly
import reikai.domain.recommendation.RecommendationOrigin
import reikai.domain.recommendation.RelatedLibraryKeys
import reikai.domain.recommendation.RelatedMangaCache
import reikai.domain.recommendation.RelatedMangaCandidate
import reikai.domain.recommendation.RelatedPool
import reikai.domain.recommendation.isInLibrary
import reikai.domain.recommendation.localIdOf
import reikai.domain.recommendation.storedOf
import reikai.presentation.browse.AddOutcome
import reikai.presentation.browse.BatchCategories
import reikai.presentation.browse.MangaLibraryAdder
import reikai.presentation.browse.catalogue.BrowseColumns
import reikai.presentation.browse.catalogue.trackBrowseColumns
import reikai.presentation.selection.EntrySelection
import reikai.presentation.selection.SelectionState
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetCustomMangaInfo
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.MR

/**
 * "See all" browse grid for the related-mangas carousel. Re-reads the whole pool from
 * [RelatedMangaCache] by manga id (never passed through the route, which carries identity only) and offers multi-select bulk add-to-library + an origin-grouping toggle.
 *
 * The pool is in-memory only, so after process death the cache is empty and the screen shows an
 * empty state (the user reopens the manga to repopulate it).
 */
@AssistedInject
class RelatedMangasBrowseViewModel(
    @Assisted private val mangaId: Long,
    // An Application, not the composition's Activity: a ViewModel outlives the Activity and would pin
    // it. Only used for two string lookups, and app locale is set app-wide, so the strings are the same.
    private val context: Context,
    private val relatedMangaCache: RelatedMangaCache,
    private val relatedLibraryKeys: RelatedLibraryKeys,
    private val libraryAdder: MangaLibraryAdder,
    private val networkToLocalManga: NetworkToLocalManga,
    private val libraryPreferences: LibraryPreferences,
    private val prepareRecommendationAssembly: PrepareRecommendationAssembly,
    private val getManga: GetManga,
    private val getCustomMangaInfo: GetCustomMangaInfo,
    @AppCoroutineScope private val appScope: CoroutineScope,
) : ViewModel() {

    val state: StateFlow<RelatedMangasBrowseViewModel.State>
        field = MutableStateFlow<RelatedMangasBrowseViewModel.State>(State())

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(mangaId: Long): RelatedMangasBrowseViewModel
    }

    val snackbarHostState = SnackbarHostState()

    // Selection plus its range anchor; `state.selectedUrls` mirrors the set for the grid.
    private var selectionState = SelectionState<String>()

    init {
        val _ = libraryPreferences.trackBrowseColumns(viewModelScope) { columns ->
            state.update { it.copy(columns = columns) }
        }
        // Read by id with Edit info applied, as the details page shows it, on a restored page as on an open one.
        viewModelScope.launchIO {
            getManga.subscribe(mangaId).combine(getCustomMangaInfo.subscribe(mangaId)) { manga, custom ->
                manga.withCustomInfo(custom).title
            }.collect { title -> state.update { it.copy(title = title) } }
        }
        viewModelScope.launchIO {
            val assembly = prepareRecommendationAssembly.await()
            // Live off the cache, so a grid opened mid-load (the menu placement opens it before the load
            // finishes) fills as the pool streams, and off the library, so a title added here or anywhere
            // else stays marked through every later emission.
            val pool = relatedMangaCache.observe(mangaId)
            combine(pool, relatedLibraryKeys.of(pool)) { entry, libraryKeys ->
                Triple(entry?.pool ?: RelatedPool.EMPTY, entry?.isComplete, libraryKeys)
            }.collect { (related, isComplete, libraryKeys) ->
                val candidates = related.candidates
                // The carousel's assembly without its cap, then what the filters hide, behind the eye toggle.
                val shown = assembly.assemble(related) + assembly.hidden(related)
                val items = shown.map {
                    BrowseItem(
                        it,
                        assembly.hideFilter.isInLibrary(it, libraryKeys),
                        hidden = assembly.hideFilter.shouldHide(it),
                    )
                }
                // No entry is a finished, empty pool: a source with no related list, or one lost with the process.
                state.update { it.copy(items = items, loading = isComplete == false && candidates.isEmpty()) }
            }
        }
    }

    fun toggleShowHidden() = state.update { it.copy(showHidden = !it.showHidden) }

    fun toggleGrouping() = state.update { it.copy(grouped = !it.grouped) }

    /** Enter selection mode from the toolbar Select button (long-press is the other entry point). */
    fun enterSelectionMode() = state.update { it.copy(selectionMode = true) }

    fun toggleSelection(url: String) = applySelection(EntrySelection.toggle(selectionState, url))

    /** Select every item between the last-toggled anchor and [url] (inclusive), in display order. */
    fun toggleRangeSelection(url: String) {
        applySelection(EntrySelection.rangeOrToggle(selectionState, url, visibleUrls()))
        state.update { it.copy(selectionMode = true) }
    }

    fun selectAll() = applySelection(EntrySelection.selectAll(selectionState, visibleUrls()))

    fun clearSelection() {
        applySelection(EntrySelection.clear())
        state.update { it.copy(selectionMode = false) }
    }

    // The one writer of the selection, outside `update`: its block re-runs when a concurrent write
    // wins, and a toggle run twice undoes itself.
    private fun applySelection(next: SelectionState<String>) {
        selectionState = next
        state.update { it.copy(selectedUrls = next.selection) }
    }

    private fun visibleUrls() = state.value.sections.flatMap { section -> section.items.map { it.candidate.manga.url } }

    fun dismissDialog() = state.update { it.copy(dialog = null) }

    /** See [localIdOf], which the details carousel shares. */
    suspend fun resolveToLocalId(candidate: RelatedMangaCandidate): Long? = networkToLocalManga.localIdOf(candidate)

    fun addSelectedToLibrary() {
        val current = state.value
        val picked = current.items.filter { it.candidate.manga.url in current.selectedUrls }
        if (picked.isEmpty()) return
        // A card badged as in the library is left out by that same answer: a source can list a library
        // series under another url, which would resolve to a second row and file the series twice.
        val selected = picked.filterNot { it.inLibrary }.map { it.candidate }

        viewModelScope.launchIO {
            // A tracker's card resolves to no installed source, so it can't be favorited.
            val stored = selected.map { networkToLocalManga.storedOf(it) }
            val skipped = stored.count { it == null }
            val resolved = stored.filterNotNull().filterNot { it.favorite }
            if (resolved.isEmpty()) {
                finishAdd(added = 0, skipped = skipped)
                return@launchIO
            }

            when (val batch = libraryAdder.resolveBatchCategories()) {
                is BatchCategories.Default -> addAndReport(resolved, batch.categoryIds, skipped = skipped)
                is BatchCategories.Ask -> state.update {
                    it.copy(dialog = Dialog.ChangeCategory(resolved, batch.initialSelection, skipped))
                }
            }
        }
    }

    fun confirmCategories(target: List<Manga>, include: List<Long>, skipped: Int) {
        viewModelScope.launchIO { addAndReport(target, include, skipped) }
    }

    private suspend fun addAndReport(mangas: List<Manga>, categoryIds: List<Long>, skipped: Int) {
        // Per entry, so one failing favorite write skips only that entry, and it reports as skipped. On
        // the app scope, so leaving See all mid-batch neither drops the rest nor stops one entry between
        // its favorite and its filing. A launch, so a failure reaches the scope's handler.
        var added = 0
        appScope.launch {
            mangas.forEach { if (libraryAdder.addToBatch(it.id, categoryIds) == AddOutcome.Added) added++ }
        }.join()
        finishAdd(added, skipped + mangas.size - added)
    }

    private suspend fun finishAdd(added: Int, skipped: Int) {
        // On the main thread, where every other selection write happens.
        withUIContext { clearSelection() }
        state.update { it.copy(dialog = null) }
        val message = if (skipped > 0) {
            context.stringResource(MR.strings.bulk_added_with_skipped, added, skipped)
        } else {
            context.stringResource(MR.strings.bulk_added_to_library, added)
        }
        snackbarHostState.showSnackbar(message)
    }

    data class BrowseItem(
        val candidate: RelatedMangaCandidate,
        val inLibrary: Boolean,
        val hidden: Boolean = false,
    )

    data class State(
        val title: String? = null,
        val items: List<BrowseItem> = emptyList(),
        val selectedUrls: Set<String> = emptySet(),
        val grouped: Boolean = false,
        val showHidden: Boolean = false,
        val dialog: Dialog? = null,
        val loading: Boolean = true,
        // Explicit so the toolbar Select button can enter selection with nothing selected yet
        val selectionMode: Boolean = false,
        val columns: BrowseColumns = BrowseColumns(),
    ) {
        val hasHidden: Boolean get() = items.any { it.hidden }

        /** Grouping only makes sense with more than one origin (else it's a single "From this source"). */
        val hasMultipleOrigins: Boolean get() = items.mapTo(HashSet()) { it.candidate.origin }.size > 1

        /**
         * The items shown given the show-hidden toggle, in the order the grid draws them: one section per
         * origin in first-appearance order when grouped, else one section with no header. Range select
         * reads this too, so it spans what lies between two covers on screen.
         */
        val sections: List<Section>
            get() {
                val visible = if (showHidden) items else items.filterNot { it.hidden }
                if (!grouped) return listOf(Section(origin = null, visible))
                return visible.groupBy { it.candidate.origin }.map { (origin, group) -> Section(origin, group) }
            }

        /** What the grid shows, derived once so the empty state and the grid read the same list. */
        val content: Content
            get() {
                if (loading) return Content.Loading
                val sections = sections
                if (sections.any { it.items.isNotEmpty() }) return Content.Items(sections)
                return Content.Empty(hiddenCount = items.count { it.hidden })
            }
    }

    /** One run of the grid; [origin] is the header above it, null in the flat view, which has none. */
    data class Section(val origin: RecommendationOrigin?, val items: List<BrowseItem>)

    sealed interface Content {
        data object Loading : Content
        data class Empty(val hiddenCount: Int) : Content
        data class Items(val sections: List<Section>) : Content
    }

    sealed interface Dialog {
        data class ChangeCategory(
            val target: List<Manga>,
            val initialSelection: List<CheckboxState.State<Category>>,
            val skippedTrackerCount: Int,
        ) : Dialog
    }
}
