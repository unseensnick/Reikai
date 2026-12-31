package reikai.presentation.novel.browse

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.filter
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.source.model.FilterList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonElement
import mihon.core.metro.AppCoroutineScope
import reikai.domain.novel.FavoritedNovels
import reikai.domain.novel.NovelRepository
import reikai.domain.source.ReikaiSourcePreferences
import reikai.domain.source.SourceKey
import reikai.domain.source.filter.genreSearch
import reikai.novel.host.NovelItem
import reikai.novel.install.LnPluginInstaller
import reikai.novel.install.LnPluginLoadFailure
import reikai.novel.source.NovelFilterState
import reikai.novel.source.NovelFilters
import reikai.novel.source.NovelListing
import reikai.novel.source.NovelListingPagingSource
import reikai.novel.source.NovelSearchPagingSource
import reikai.novel.source.NovelSource
import reikai.novel.source.NovelSourceManager
import reikai.presentation.browse.catalogue.BrowseColumns
import reikai.presentation.browse.catalogue.trackBrowseColumns
import reikai.presentation.browse.catalogue.trackDisplayMode
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.domain.library.model.LibraryDisplayMode
import tachiyomi.domain.library.service.LibraryPreferences

/**
 * Per-source light-novel browse state holder. The source is pre-picked (the Browse Sources tab is the
 * picker), so this jumps straight to a catalog and mirrors the manga browse's listing model: a
 * Popular / Latest toggle plus a filters draft and a search query (pinned by
 * [reikai.presentation.browse.catalogue.EntryBrowseBehavior]), paged through Paging 3 over a
 * [reikai.novel.source.BaseNovelPagingSource]. The screen is a pure renderer over [NovelBrowseState]
 * plus the pager flow.
 */
@AssistedInject
class NovelBrowseViewModel(
    @Assisted private val sourceId: String,
    @Assisted private val initialQuery: String,
    @Assisted private val startLatest: Boolean,
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val installer: LnPluginInstaller,
    private val manager: NovelSourceManager,
    private val novelRepository: NovelRepository,
    private val libraryAdder: NovelLibraryAdder,
    private val reikaiSourcePreferences: ReikaiSourcePreferences,
    private val sourcePreferences: SourcePreferences,
    private val getIncognitoState: GetIncognitoState,
    private val libraryPreferences: LibraryPreferences,
) : ViewModel() {

    val state: StateFlow<NovelBrowseState>
        field = MutableStateFlow<NovelBrowseState>(NovelBrowseState())

    /** The grid layout (comfortable / compact / list), persisted via [ReikaiSourcePreferences] and
     *  carried in [NovelBrowseState] by [trackDisplayMode], which states why. */
    private val displayModePreference = reikaiSourcePreferences.novelBrowseDisplayMode

    fun setDisplayMode(mode: LibraryDisplayMode) = displayModePreference.set(mode)

    // Same preference and same load-time snapshot as manga browse (BrowseSourceViewModel).
    private val hideInLibraryItems = sourcePreferences.hideInLibraryItems.get()

    /**
     * Flow of Pager flow tied to what the state says is being paged. Rebuilt only when those inputs
     * change, so editing the filter draft refetches nothing until Apply writes it.
     */
    val novelPagerFlowFlow: StateFlow<Flow<PagingData<NovelItem>>> = state
        .map { it.pagerInput }
        .distinctUntilChanged()
        .map { input ->
            if (input == null) {
                emptyFlow()
            } else {
                Pager(PagingConfig(pageSize = PAGE_SIZE)) {
                    if (input.isSearch) {
                        NovelSearchPagingSource(input.source, input.query, input.filters)
                    } else {
                        NovelListingPagingSource(input.source, input.listing, input.filters)
                    }
                }.flow
                    // Drop already-favorited results when Hide-entries-already-in-library is on,
                    // against the live favorited-key set (the same check the in-library badge uses).
                    .map { data ->
                        data.filter { !hideInLibraryItems || !state.value.favoritedKeys.contains(sourceId, it.path) }
                    }
                    .cachedIn(viewModelScope)
            }
        }
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyFlow())

    init {
        // Shared with the manga catalogue, which owes the same invariant.
        val _ = displayModePreference.trackDisplayMode(viewModelScope) { mode ->
            state.update { it.copy(displayMode = mode) }
        }
        val _ = libraryPreferences.trackBrowseColumns(viewModelScope) { columns ->
            state.update { it.copy(columns = columns) }
        }

        // In-library marking: favorited (source, url) keys so results already saved are dimmed +
        // badged like the manga catalogue. Read-only; nothing written back.
        viewModelScope.launchIO {
            novelRepository.getFavoritedKeysAsFlow().collectLatest { keys ->
                state.update { it.copy(favoritedKeys = keys) }
            }
        }
        viewModelScope.launchIO { loadSource() }
    }

    /** Resolve the plugin and seed the first listing. Opened from global search with a query, it
     *  jumps straight to those results instead. */
    private suspend fun loadSource(load: suspend () -> Unit = installer::ensureLoaded) {
        val _ = runCatchingCancellable { load() }
        val source = manager.get(sourceId)
        if (source == null) {
            val failure = installer.failures.value.values.firstOrNull { it.pluginId == sourceId }
            state.update { it.copy(missingSourceLabel = manager.nameOf(sourceId), loadFailure = failure) }
            return
        }
        // Recorded here rather than at the Sources row, so every route into a catalogue marks it
        // the way manga's does: global search, a details source link and the migration picker too.
        if (!getIncognitoState.await(SourceKey.Novel(sourceId))) {
            reikaiSourcePreferences.lastUsedSource.set(SourceKey.Novel(sourceId))
        }
        // Seeded here rather than switched once the screen is up: the Sources row's Latest button
        // would otherwise page Popular first and throw that fetch away.
        val listing = if (startLatest && source.supportsLatest) NovelListing.Latest else NovelListing.Popular
        state.update {
            it.copy(
                source = source,
                filterDraft = source.filters?.defaultState(),
                query = initialQuery,
                listing = listing,
            )
        }
    }

    /** Load a plugin that threw while loading again, through the screen's loading state. */
    fun retryLoad() {
        state.update { it.copy(missingSourceLabel = null, loadFailure = null) }
        viewModelScope.launchIO { loadSource { installer.retryLoad(sourceId) } }
    }

    /** Switch the Popular / Latest listing, clearing any active search and filters, and page from the start. */
    fun setListing(listing: NovelListing) {
        state.update { it.copy(listing = listing, query = "", appliedFilters = null, filtersApplied = false) }
    }

    /** Run a search; a blank query falls back to the current Popular / Latest listing. */
    fun search(query: String) {
        state.update { it.copy(query = query) }
    }

    /**
     * Apply the filter draft where the source's filters apply: to the listing for an LNReader plugin,
     * whose search takes none, and to a search of [query] for a Mihon filter list.
     */
    fun applyFilters(query: String = state.value.query) {
        val source = state.value.source ?: return
        val toSearch = source.filters?.applyToSearch == true
        state.update {
            it.copy(
                query = if (toSearch) query else "",
                appliedFilters = it.filterDraft?.freshlyApplied(),
                filtersApplied = true,
            )
        }
    }

    /**
     * Search [genre] by the rule manga's catalogue shares ([genreSearch]): through the source's filter of
     * that name with no query, or as the text over the defaults. Returns whether the filter matched.
     */
    fun searchGenre(genre: String): Boolean {
        val filters = state.value.source?.filters
        val search = genreSearch(genre, filters?.defaultState()) { filters?.defaultsWithGenre(genre) }
        if (search.query == null) {
            state.update { it.copy(query = "", filterDraft = search.filters) }
            applyFilters()
        } else {
            state.update {
                it.copy(
                    query = search.query,
                    filterDraft = search.filters,
                    appliedFilters = null,
                    filtersApplied = false,
                )
            }
        }
        return search.query == null
    }

    /**
     * Run a saved search over the filters already set, with its own query or none, never the one typed
     * before, as [NovelSavedSearchRun] says, which the feed row follows too.
     */
    fun applySavedSearch(query: String?) {
        val source = state.value.source ?: return
        when (val run = NovelSavedSearchRun.of(source.filters?.applyToSearch == true, query)) {
            is NovelSavedSearchRun.SearchWithFilters -> state.update {
                it.copy(
                    query = run.query,
                    appliedFilters = it.filterDraft?.freshlyApplied(),
                    filtersApplied = true,
                )
            }
            is NovelSavedSearchRun.PlainSearch -> state.update {
                it.copy(
                    query = run.query,
                    filterDraft = source.filters?.defaultState(),
                    appliedFilters = null,
                    filtersApplied = false,
                )
            }
            NovelSavedSearchRun.FilteredPopular -> state.update {
                it.copy(
                    listing = NovelListing.Popular,
                    query = "",
                    appliedFilters = it.filterDraft?.freshlyApplied(),
                    filtersApplied = true,
                )
            }
        }
    }

    fun setFilterValue(key: String, value: JsonElement) = state.update {
        val draft = it.filterDraft as? NovelFilterState.LnValues ?: return@update it
        it.copy(filterDraft = draft.copy(values = draft.values + (key to value)))
    }

    /** The Mihon filter dialog edits its list in place and hands it back here. */
    fun setFilters(filters: FilterList) = state.update { it.copy(filterDraft = NovelFilterState.Filters(filters)) }

    /** Replace the whole draft at once, which restoring a saved search does before applying it. */
    fun setFilterState(filters: NovelFilterState?) = state.update { it.copy(filterDraft = filters) }

    fun resetFilters() = state.update {
        it.copy(filterDraft = it.source?.filters?.defaultState(), filterResets = it.filterResets + 1)
    }

    private val suggestionLookup = FilterSuggestionLookup(viewModelScope) { key, query ->
        (state.value.source?.filters as? NovelFilters.LnSchema)?.suggestions?.suggest(key, query).orEmpty()
    }

    /** The suggestions for what is being typed into one of the plugin's filters. */
    val filterSuggestions: StateFlow<FilterSuggestions?> = suggestionLookup.shown

    fun askFilterSuggestions(key: String, text: String) = suggestionLookup.ask(key, text)

    fun openFilterSheet() = state.update { it.copy(filterSheetOpen = true) }
    fun closeFilterSheet() = state.update { it.copy(filterSheetOpen = false) }
    fun openSettingsSheet() = state.update { it.copy(settingsSheetOpen = true) }
    fun closeSettingsSheet() = state.update { it.copy(settingsSheetOpen = false) }

    val addFlow = NovelAddFlow(libraryAdder, viewModelScope, appScope)

    /**
     * Store [item], unfavorited, as a migration target the library can point at, and leave the outcome
     * in [NovelBrowseState.migrationPick] for the screen to report: the store can outlive a configuration
     * change, and a callback taken from the composition would pop a dead back stack. A row that cannot
     * be stored stays here, so the reader can pick another result.
     */
    fun pickAsMigrationTarget(item: NovelItem) {
        viewModelScope.launchIO {
            val stored = libraryAdder.materialize(item, sourceId)
            val pick = stored?.let { NovelBrowseState.MigrationPick.Stored(it.id) }
                ?: NovelBrowseState.MigrationPick.Unavailable
            state.update { it.copy(migrationPick = pick) }
        }
    }

    fun consumeMigrationPick() = state.update { it.copy(migrationPick = null) }

    // A novel source id is the plugin's String id, not the Long the manga side uses.
    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(sourceId: String, initialQuery: String, startLatest: Boolean): NovelBrowseViewModel
    }

    companion object {
        // 20 is the common lnreader page size, so this keeps Paging's prefetch aligned with what a
        // plugin actually returns per request.
        private const val PAGE_SIZE = 20
    }
}

/**
 * Per-source browse state. The source is always pre-picked; the results themselves live in the
 * pager rather than here. [filterDraft] is the filter-sheet draft, seeded from the source's defaults
 * and applied on demand.
 */
data class NovelBrowseState(
    val source: NovelSource? = null,
    val listing: NovelListing = NovelListing.Popular,
    /** Empty for the popular/latest listing, non-empty when a search is active. */
    val query: String = "",
    val filterDraft: NovelFilterState? = null,
    val filterResets: Int = 0,
    /** The filters the pager last received, written by Apply; null means the source's defaults. */
    val appliedFilters: NovelFilterState? = null,
    /** Whether Apply has run since the last listing switch, which drives the Filter chip.
     *  Deliberately on upstream's terms rather than on whether the values differ from the
     *  defaults: manga lights the chip for any search-shaped listing, so a reset-then-apply keeps
     *  it lit there, and this keeps the two types answering alike. */
    val filtersApplied: Boolean = false,
    /** The source's last known name, set when no installed source has its id. */
    val missingSourceLabel: String? = null,
    /** Why the plugin with this source's id did not load, when it is installed but failed. */
    val loadFailure: LnPluginLoadFailure? = null,
    /** (source, url) pairs in the library, for in-library marking of results. */
    val favoritedKeys: FavoritedNovels = FavoritedNovels.None,
    val filterSheetOpen: Boolean = false,
    val settingsSheetOpen: Boolean = false,
    /** The grid layout. Held here for the same reason the manga state holds it: the catalogue
     *  screen renders from this flow, so a value it cannot observe never reaches the grid. */
    val displayMode: LibraryDisplayMode = LibraryDisplayMode.default,
    /** The grid's column counts, carried for the same reason as [displayMode]. */
    val columns: BrowseColumns = BrowseColumns(),
    /** A migration-target pick the screen has yet to report. */
    val migrationPick: MigrationPick? = null,
) {
    sealed interface MigrationPick {
        data class Stored(val targetId: Long) : MigrationPick

        /** The result could not be stored, so there is nothing to migrate onto. */
        data object Unavailable : MigrationPick
    }

    /** What the pager pages, or null until the source resolves. The filter draft is deliberately
     *  absent: only [appliedFilters] reaches the pager, so editing filters refetches nothing. */
    internal val pagerInput: NovelPagerInput?
        get() = source?.let { NovelPagerInput(it, listing, query, appliedFilters) }
}

/** The pager's inputs. Equality decides when paging restarts, so a [NovelSource] compares by identity,
 *  which is what we want: it is resolved once per screen. */
internal data class NovelPagerInput(
    val source: NovelSource,
    val listing: NovelListing,
    val query: String,
    val filters: NovelFilterState?,
) {
    /** A query searches; so do applied filters whose format sends them with the search. */
    val isSearch: Boolean
        get() = query.isNotBlank() || (filters != null && source.filters?.applyToSearch == true)
}

/** A new wrapper for a list edited in place, so the pager sees an Apply; LNReader values compare by value. */
private fun NovelFilterState.freshlyApplied(): NovelFilterState = when (this) {
    is NovelFilterState.Filters -> NovelFilterState.Filters(list)
    is NovelFilterState.LnValues -> this
}
