package reikai.presentation.library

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
import eu.kanade.core.preference.PreferenceMutableState
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.presentation.manga.DownloadAction
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.ui.library.LibraryItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.WhileSubscribed
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mihon.core.metro.AppCoroutineScope
import reikai.data.local.CombinableSeries
import reikai.data.local.CombineLocalVolumes
import reikai.data.local.LocalVolumeMove
import reikai.domain.category.categoriesForContentType
import reikai.domain.category.categoryDiff
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.CATEGORY_SORT_CUSTOMIZED
import reikai.domain.library.CategorySortOrder
import reikai.domain.library.ContentType
import reikai.domain.library.HideSeries
import reikai.domain.library.LibraryManualOrderRepository
import reikai.domain.library.LibrarySortFields
import reikai.domain.library.ManualOrderPosition
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.library.TagAliases
import reikai.domain.library.includes
import reikai.domain.library.isSortOverridden
import reikai.domain.library.librarySortComparator
import reikai.domain.library.reorderedPositions
import reikai.domain.library.singleContentType
import reikai.domain.library.sortForCategory
import reikai.domain.library.sortsOnItsOwn
import reikai.domain.library.tagAliasesFlow
import reikai.domain.library.toSortMode
import reikai.domain.library.within
import reikai.domain.stats.inMenus
import reikai.presentation.browse.browseLanguageLabel
import reikai.presentation.components.VolumeMoves
import reikai.presentation.components.chipUpdating
import reikai.presentation.selection.EntrySelection
import reikai.presentation.selection.SelectionState
import reikai.presentation.selection.SelectionStore
import reikai.presentation.translate.queuedMessage
import reikai.translate.Payees
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.domain.category.interactor.SetSortModeForCategory
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.library.model.LibraryDisplayMode
import tachiyomi.domain.library.model.LibrarySort
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.i18n.MR
import kotlin.time.Duration.Companion.seconds

/**
 * Orchestrates the library over its per-type [LibraryProvider]s: owns the selection, dispatches the
 * bulk actions, and decides which provider drives a view. The selection lives here because a combined
 * list holds both types and a range-select can span them, which neither model can compute; entries are
 * keyed by [EntryId] for the same reason, a manga and a novel being able to share a raw row id.
 * [providersFor] answers with every provider whose rows belong in a view, both under [ContentType.ALL];
 * [behaviorFor] still fails loudly there, since one behaviour cannot answer for two content types.
 */
@AssistedInject
class LibraryEngine(
    // Assisted: each provider wraps a ViewModel the screen has already resolved, so the list can only
    // be built at the call site.
    @Assisted private val providers: List<LibraryProvider>,
    // Constructor parameters rather than lazy lookups, so a test can drive the assembly. Selection is
    // pruned to what the assembly kept, and a rule about the assembly can only be pinned by a test
    // that can actually run one.
    private val reikaiLibraryPreferences: ReikaiLibraryPreferences,
    private val libraryPreferences: LibraryPreferences,
    private val categoryRepository: CategoryRepository,
    private val setSortModeForCategory: SetSortModeForCategory,
    private val uiPreferences: UiPreferences,
    // Only the dynamic-grouping assembly needs these: the group labels and the track-status ordering.
    private val context: Context,
    private val trackerManager: TrackerManager,
    private val manualOrderRepository: LibraryManualOrderRepository,
    // A stored order must land even when the drop closes the screen, as every library write does.
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val combineLocalVolumes: CombineLocalVolumes,
    private val hideSeries: HideSeries,
    private val libraryResume: LibraryResume,
) : ViewModel() {

    /** The library's snackbar and its local volume moves, kept with the engine so a rotation keeps an Undo. */
    val volumeMoves = VolumeMoves(viewModelScope, SnackbarHostState())

    /**
     * Only the first [viewModel] call for a given store builds the engine; later calls return that
     * instance and ignore this factory. That is what keeps exactly one adapter pair alive, so do not
     * "fix" it into something that expects to run per composition.
     */
    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(providers: List<LibraryProvider>): LibraryEngine
    }

    // The flows below are `by lazy` so constructing the engine touches no coroutine scope: only the
    // view ever reads a preference-backed flow, and a selection test that never renders should not
    // start one.

    /**
     * The Manga / Novels chip. It lives here rather than on either provider because it decides which
     * provider drives the view, which is the engine's job and not one content type's.
     */
    val contentType: StateFlow<ContentType> by lazy {
        reikaiLibraryPreferences.libraryContentType.changes()
            .stateIn(viewModelScope, SharingStarted.Eagerly, reikaiLibraryPreferences.libraryContentType.get())
    }

    /**
     * The series hidden from the library view, null until first read. Eager once started, because the
     * tag picker reads it synchronously when it opens; the assembly waits for it rather than drawing a
     * hidden series for a frame.
     */
    private val hiddenSeries: StateFlow<Set<EntryId>?> by lazy {
        hideSeries.subscribeAll().stateIn(viewModelScope, SharingStarted.Eagerly, null)
    }

    /** Whether the overflow menu offers Statistics. */
    val statsInMenus: StateFlow<Boolean> by lazy { uiPreferences.statsShortcut.inMenus(viewModelScope) }

    /**
     * The library-wide display config, hoisted off the manga model because it is one setting for the
     * whole library rather than one per content type.
     */
    val display: StateFlow<LibraryDisplayState> by lazy {
        combine(
            reikaiLibraryPreferences.libraryStateFlow(),
            libraryPreferences.categoryTabs.changes(),
            libraryPreferences.categoryNumberOfItems.changes(),
        ) { reikai, showCategoryTabs, showItemCounts ->
            LibraryDisplayState(reikai, showCategoryTabs, showItemCounts)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, LibraryDisplayState())
    }

    /**
     * The assembled list the tab renders: the providers' row flows concatenated per the chip, then either
     * bucketed into real categories by [assembleLibrary] or into dynamic groups by
     * [assembleDynamicGroups], whichever the one library-wide grouping preference asks for. Null until
     * every provider in the view has loaded its rows, which the tab draws as loading.
     * `by lazy` like every preference-backed member: eager resolution breaks direct construction in tests.
     */
    val assembled: StateFlow<LibraryAssembled?> by lazy {
        // Two halves, because kotlin's typed `combine` caps at five inputs. AssemblyPrefs is built in the
        // outer transform where both are in scope; a partial one from either half would be a trap.
        val prefsFlow = combine(
            combine(
                libraryPreferences.sortingMode.changes(),
                libraryPreferences.randomSortSeed.changes(),
                reikaiLibraryPreferences.showHiddenCategories.changes(),
                reikaiLibraryPreferences.categorySortOrder.changes(),
                libraryPreferences.categoryNumberOfItems.changes(),
                ::ListPrefs,
            ),
            combine(
                reikaiLibraryPreferences.groupLibraryBy.changes(),
                reikaiLibraryPreferences.collapsedDynamicCategories.changes(),
                reikaiLibraryPreferences.collapsedDynamicAtBottom.changes(),
                reikaiLibraryPreferences.tagAliasesFlow(),
                ::GroupPrefs,
            ),
        ) { list, group ->
            AssemblyPrefs(
                sort = list.sort,
                seed = list.seed.toLong(),
                showHidden = list.showHidden,
                categorySortOrder = list.categorySortOrder,
                showCounts = list.showCounts,
                groupBy = group.groupBy,
                // The grouping reads collapse only to move collapsed groups down, so a tap without that
                // setting leaves the assembly alone.
                collapsedDynamic = if (group.collapsedDynamicAtBottom) group.collapsedDynamic else emptySet(),
                collapsedDynamicAtBottom = group.collapsedDynamicAtBottom,
                tagAliases = group.tagAliases,
            )
        }.distinctUntilChanged()
        val manualFlow = combine(
            manualOrderRepository.subscribeAll(),
            manualOrderRepository.subscribeBases(),
        ) { positions, bases -> ManualOrder(manualPositionsByCategory(positions), bases) }
        combine(
            activeAssemblyInputs(contentType, providers),
            categoryRepository.getUnfilteredAsFlow(),
            prefsFlow,
            manualFlow,
            hiddenSeries.filterNotNull(),
        ) { inputs, allCategories, prefs, manual, hidden ->
            // Piggybacked here rather than a collector of its own so it runs exactly when the list
            // changes: a selected entry the assembly dropped must leave the selection too, or the
            // toolbar count promises more than the verbs will touch. Pruned after the assembly, not
            // before it, because a filter is not the only thing that can drop an entry: a hidden
            // category, an emptied bucket and a lagging dynamic group all do, and those leave the
            // entry in the providers' rows, where the verbs would still find and act on it.
            // No assembly says nothing about what is on screen, so it prunes nothing.
            assembleFor(inputs, allCategories, prefs, manual, hidden)
                ?.also { pruneSelection(it.presentIds) }
        }
            // The transform sorts and buckets the whole library; keep it off the main thread.
            .flowOn(Dispatchers.Default)
            // Shared while subscribed, because this is what holds both providers' subscriber gates open:
            // eager here would keep the models' queries re-running on every write for as long as the app
            // runs, hidden or not. The chip and the display config below
            // stay eager instead, on the rule the recents engine states: a value a verb reads
            // synchronously is not shared while subscribed. `randomEntry` reads this one, and it holds
            // because a share that has emitted keeps its last value after the window closes.
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5.seconds), null)
    }

    /** Whether a library update behind the chip is running, so the pull-to-refresh spinner follows it. */
    val refreshing: StateFlow<Boolean> by lazy {
        chipUpdating(contentType, providers.map { it.contentType to it.updating })
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5.seconds), false)
    }

    private suspend fun assembleFor(
        inputs: ActiveAssemblyInputs,
        allCategories: List<Category>,
        prefs: AssemblyPrefs,
        manual: ManualOrder,
        hidden: Set<EntryId>,
    ): LibraryAssembled? {
        val chip = inputs.chip
        val active = providersFor(chip)
        val shown = inputs.perProvider.filterNotNull()
        // A provider in the view that has not loaded yet means no assembly, never one without its rows:
        // the tab would draw that as the whole library, short by every entry of that type. One outside
        // the view is not waited for, or the Manga chip would sit behind the novel plugins loading.
        // A hidden series leaves here, before bucketing, so every count, selection and pick follows.
        val (hiddenRows, rows) = shown.flatMap { it.rows ?: return null }
            .partition { isHiddenFromLibrary(it, hidden) }
        val searchActive = shown.any { !it.searchQuery.isNullOrEmpty() }
        // Lazy per provider, so only a view actually sorting by tracker score pays the computation.
        val means = active.associate { it.contentType to lazy(it::trackerMeans) }
        val fields = libraryItemSortFields { item -> means[item.entryId.contentType]?.value?.get(item.id) }
        val assembledList = if (prefs.groupBy == LibraryGroup.BY_DEFAULT) {
            val categories = categoriesForContentType(allCategories, chip)
            val inputs = LibraryAssemblyInputs(
                globalSort = prefs.sort,
                randomSeed = prefs.seed,
                showHiddenCategories = prefs.showHidden,
                categorySortOrder = prefs.categorySortOrder,
                manualPositions = manual.positions,
                manualBases = manual.bases,
            )
            assembleLibrary(rows, categories, inputs, fields)
        } else {
            assembleDynamicGroups(active, rows, prefs, fields)
        }
        val byType = providers.associateBy { it.contentType }
        // Here, on Default, rather than at read: the tab reads every bucket's size on Main (row starts,
        // header indices, the whole-library count), so a lazy overlay ran the whole pass there anyway.
        val itemsByKey = assembledList.associate { (bucket, items) ->
            bucket.key to items.map { item -> byType[item.entryId.contentType]?.overlaid(item) ?: item }
        }
        val showCounts = prefs.showCounts || searchActive
        return LibraryAssembled(
            chip = chip,
            buckets = assembledList.map { it.first },
            presentIds = presentIdsOf(assembledList),
            items = { bucket -> itemsByKey[bucket.key].orEmpty() },
            counts = { bucket -> if (showCounts) itemsByKey[bucket.key]?.size else null },
            isAllHidden = rows.isEmpty() && hiddenRows.isNotEmpty(),
        )
    }

    /**
     * Dynamic grouping over the union: concatenate the active providers' feeds and run the shared kernel
     * ONCE, so a tag or tracking status shared by a manga and a novel lands in one bucket. The feeds are
     * EntryId-keyed and the two id spaces are disjoint, so plain list and map concatenation is safe.
     * Two deliberate divergences from the category path, both matching the per-type builders: hidden
     * categories are not consulted (a synthetic group cannot be hidden), and the category-sort-order
     * preference goes to the kernel, which orders the groups itself.
     */
    private suspend fun assembleDynamicGroups(
        active: List<LibraryProvider>,
        rows: List<LibraryItem>,
        prefs: AssemblyPrefs,
        fields: LibrarySortFields<LibraryItem>,
    ): List<Pair<LibraryBucket, List<LibraryItem>>> {
        val feeds = active.map { it.dynamicGroupingFeed(prefs.groupBy) }
        val grouped = LibraryDynamicGrouping.build(
            items = feeds.flatMap { it.items },
            groupType = prefs.groupBy,
            collapsedDynamicCategories = prefs.collapsedDynamic,
            collapsedDynamicAtBottom = prefs.collapsedDynamicAtBottom,
            unknownLabel = context.stringResource(MR.strings.unknown),
            notTrackedLabel = context.stringResource(MR.strings.not_tracked),
            ungroupedLabel = context.stringResource(MR.strings.group_ungrouped),
            categorySortOrder = prefs.categorySortOrder,
            tagAliases = prefs.tagAliases,
            sourceMeta = feeds.fold(emptyMap()) { acc, feed -> acc + feed.sourceMeta },
            trackStatuses = feeds.fold(emptyMap()) { acc, feed -> acc + feed.trackStatuses },
            languageCodes = feeds.fold(emptyMap()) { acc, feed -> acc + feed.languageCodes },
            statusNames = feeds.fold(emptyMap()) { acc, feed -> acc + feed.statusNames },
            languageDisplay = { browseLanguageLabel(it, context) },
            // Built from every logged-in tracker, not one type's: ranking by one side's trackers would
            // drop the other's statuses to the fallback rank. The kernel only calls it for track status.
            trackingStatusOrder = if (prefs.groupBy == LibraryGroup.BY_TRACK_STATUS) {
                LibraryTrackingStatusOrder.build(trackerManager.loggedInTrackers()) { context.stringResource(it) }
            } else {
                { it }
            },
        )
        // Dynamic groups carry no per-category override, so every bucket sorts by the global sort.
        val comparator = librarySortComparator(
            prefs.sort.type.toSortMode(),
            prefs.sort.isAscending,
            prefs.seed,
            fields,
        )
        // The feed reads a state snapshot that can lag the rows emission by a tick, so an id with no row
        // is dropped and the next emission reconciles. A bucket left empty then hides, as everywhere else.
        val rowsByEntryId = rows.associateBy { it.entryId }
        return grouped.mapNotNull { (bucket, ids) ->
            val items = ids.mapNotNull { rowsByEntryId[it] }
            if (items.isEmpty()) null else bucket to items.sortedWith(comparator)
        }
    }

    private data class ListPrefs(
        val sort: LibrarySort,
        val seed: Int,
        val showHidden: Boolean,
        val categorySortOrder: CategorySortOrder,
        val showCounts: Boolean,
    )

    private data class ManualOrder(val positions: Map<Long, Map<EntryId, Long>>, val bases: Map<Long, Long>)

    private data class GroupPrefs(
        val groupBy: Int,
        val collapsedDynamic: Set<String>,
        val collapsedDynamicAtBottom: Boolean,
        val tagAliases: TagAliases,
    )

    private data class AssemblyPrefs(
        val sort: LibrarySort,
        val seed: Long,
        val showHidden: Boolean,
        val categorySortOrder: CategorySortOrder,
        val showCounts: Boolean,
        val groupBy: Int,
        val collapsedDynamic: Set<String>,
        val collapsedDynamicAtBottom: Boolean,
        val tagAliases: TagAliases,
    )

    /** Grid shape, the other half of the display config. Both are library-wide, not per content type. */
    private val grid by lazy { LibraryGridState(libraryPreferences, viewModelScope) }

    fun displayMode(): PreferenceMutableState<LibraryDisplayMode> = grid.displayMode

    fun columnsForOrientation(isLandscape: Boolean): PreferenceMutableState<Int> = grid.columns(isLandscape)

    private val selectionStore = SelectionStore<EntryId>()
    val selection: StateFlow<Set<EntryId>> = selectionStore.selection

    /**
     * Drop selected ids the assembly no longer holds. What the assembly excluded is gone from this
     * view until a setting changes; what navigation hides is not pruned, because a collapsed
     * category and an off-screen pager page are one gesture from being back and their entries are
     * still the library's.
     */
    private fun pruneSelection(present: Set<EntryId>) = selectionStore.retain(present)

    private val mutableDialog = MutableStateFlow<LibraryDialog?>(null)
    val dialog: StateFlow<LibraryDialog?> = mutableDialog.asStateFlow()

    /** Anchor for range-select; not reactive, it only decides how the next long-press behaves. */
    private var lastSelectionBucket: String? = null

    /** Every provider contributing rows to a [contentType] view. Both of them for [ContentType.ALL]. */
    fun providersFor(contentType: ContentType): List<LibraryProvider> =
        providers.filter { contentType.includes(it.contentType) }

    /** Of these providers, the ones that actually own an entry in [entries]. */
    private fun List<LibraryProvider>.owning(entries: Set<EntryId>): List<LibraryProvider> =
        filter { provider -> entries.any { it.contentType == provider.contentType } }

    /** The behaviour driving a [contentType] view. */
    fun behaviorFor(contentType: ContentType): LibraryBehavior =
        providersFor(contentType).singleOrNull()
            ?: error("A mixed $contentType library needs a behaviour combining both providers' state")

    /**
     * Search every provider in view. Fanning out keeps both models' queries in sync under All, so the
     * assembled rows from each side are filtered by the same text.
     */
    fun search(contentType: ContentType, query: String?) {
        providersFor(contentType).forEach { it.search(query) }
    }

    /**
     * A search sent from another screen, which lands on the chip of its type, or on the shown type's
     * while Show hides that one, since a details screen opened by link can ask for either.
     */
    fun searchFrom(requested: ContentType, query: String?) {
        val type = requested.within(reikaiLibraryPreferences.shownContent.get())
        setContentType(type)
        search(type, query)
    }

    /**
     * Persist a chip's settled page, which [initialPageFor] seeds that chip's pager from. Per chip: the
     * three pagers index different category lists, so one shared key meant a swipe under All rewrote
     * the Manga chip's restore point with a foreign index.
     */
    fun updateActiveCategoryIndex(contentType: ContentType, index: Int) {
        lastUsedCategoryPref(contentType).set(index)
    }

    /** The restore page for a chip's pager, read once at pager construction. */
    fun initialPageFor(contentType: ContentType): Int = lastUsedCategoryPref(contentType).get()

    /**
     * Where a chip's settled page is kept. App state for every chip, as Mihon keeps its own: a page
     * index describes this device's category list, so a backup must not carry it to another.
     */
    internal fun lastUsedCategoryPref(contentType: ContentType): Preference<Int> = when (contentType) {
        ContentType.MANGA -> libraryPreferences.lastUsedCategory
        ContentType.NOVELS -> reikaiLibraryPreferences.lastUsedNovelCategory
        ContentType.ALL -> reikaiLibraryPreferences.lastUsedAllCategory
    }

    /** The one library-wide global sort (chip-free since the sort preferences unified). */
    val globalSort: StateFlow<LibrarySort> by lazy {
        libraryPreferences.sortingMode.changes()
            .stateIn(viewModelScope, SharingStarted.Eagerly, libraryPreferences.sortingMode.get())
    }

    /**
     * The settings sheet a [contentType] describes: the library-wide members, built here once for every
     * view, plus the view's own [LibraryProviderSettings]. Built once per view and kept, since the All
     * view's category union is a flow on this scope.
     */
    fun settingsFor(contentType: ContentType): LibrarySettingsBinding = settingsBindings.getValue(contentType).value

    private val settingsBindings: Map<ContentType, Lazy<LibrarySettingsBinding>> =
        ContentType.entries.associateWith { type -> lazy { settingsBinding(type, providerSettingsFor(type)) } }

    private fun settingsBinding(type: ContentType, view: LibraryProviderSettings) = LibrarySettingsBinding(
        filterAxes = view.filterAxes,
        trackerFilter = libraryPreferences::filterTracking,
        categoryFilter = LibraryCategoryFilter(
            enabled = reikaiLibraryPreferences.filterCategories,
            included = reikaiLibraryPreferences.filterCategoriesInclude,
            excluded = reikaiLibraryPreferences.filterCategoriesExclude,
        ),
        tagFilter = LibraryTagFilter(reikaiLibraryPreferences) {
            offeredTags(providersFor(type).flatMap { it.seriesTagRows() }, hiddenSeries.value.orEmpty())
        },
        categories = view.categories,
        groupMode = reikaiLibraryPreferences.groupLibraryBy,
        globalSort = globalSort,
        setSort = ::setSort,
        resetSort = ::resetSort,
        resetManualOrder = ::resetManualOrder,
    )

    /**
     * Every axis writes a library-wide preference, so the All view shows each axis either type shows, over
     * every category. Each type's axes are libraryFilterAxes over its own update restrictions, so they differ
     * only by the custom-interval axis, and the longer list holds every axis of the other.
     */
    private fun providerSettingsFor(contentType: ContentType): LibraryProviderSettings {
        providersFor(contentType).singleOrNull()?.let { return it.settings }
        val axes = providers.map { it.settings.filterAxes }
        fun widest(lists: List<List<LibraryFilterAxis>>) = lists.maxBy { it.size }
        return providersFor(ContentType.MANGA).single().settings.copy(
            filterAxes = combine(axes) { widest(it.toList()) }
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), widest(axes.map { it.value })),
            categories = categoryRepository.subscribeAllInCategoryOrder(reikaiLibraryPreferences)
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), emptyList()),
        )
    }

    private fun setSort(categoryId: Long?, type: LibrarySort.Type, direction: LibrarySort.Direction) {
        viewModelScope.launchIO {
            if (type == LibrarySort.Type.Manual) recordManualBases(categoryId)
            setSortModeForCategory.await(categoryId, type, direction)
        }
    }

    /**
     * The categories a sort chosen from [categoryId]'s sheet applies to, by the rule the write uses: that
     * category alone when it keeps sorts of its own, otherwise every category following the global sort.
     */
    private suspend fun sortScope(categoryId: Long?, type: LibrarySort.Type): List<Category> {
        val all = categoryRepository.getUnfiltered()
        val category = categoryId?.let { id -> all.find { it.id == id } }
        if (sortsOnItsOwn(category, type, libraryPreferences.categorizedDisplaySettings.get())) {
            return listOfNotNull(category)
        }
        return all.filterNot(::isSortOverridden)
    }

    /** Keeps the sort each category shows before it turns Manual, which orders what has no position yet. */
    private suspend fun recordManualBases(categoryId: Long?) {
        val global = libraryPreferences.sortingMode.get()
        sortScope(categoryId, LibrarySort.Type.Manual).forEach { category ->
            val shown = sortForCategory(category, global)
            if (shown.type != LibrarySort.Type.Manual) manualOrderRepository.setBase(category.id, shown.flag)
        }
    }

    // One write at a time, so a drop reads the order the previous one left; Undo waits on the drop it undoes,
    // since a tap can land before that drop's write has.
    private val manualOrderLane = Mutex()
    private var undoableMove: Pair<Long, Deferred<List<ManualOrderPosition>>>? = null

    /**
     * Stores [order], the tiles shown of [category], as its Manual order. Under a content-type chip the other
     * type's tiles are hidden and keep their places ([reorderedPositions]). Each merged series' members share
     * its position, as its lead can change. The order it replaces is kept for [undoManualMove].
     */
    fun moveInCategory(category: Category, order: List<LibraryItem>) {
        val tiles = order.map { item -> item.memberIds().mapTo(HashSet()) { item.entryId.contentType to it } }
        val move = CompletableDeferred<List<ManualOrderPosition>>()
        // Launched rather than async, so a failed write reaches the app scope's handler and not only an Undo.
        appScope.launch(Dispatchers.IO) {
            runCatching {
                manualOrderLane.withLock {
                    val previous = manualOrderRepository.getCategory(category.id)
                    manualOrderRepository.replaceCategory(category.id, reorderedPositions(category.id, previous, tiles))
                    previous
                }
            }
                .onSuccess(move::complete)
                .onFailure {
                    move.completeExceptionally(it)
                    throw it
                }
        }
        undoableMove = category.id to move
    }

    /** Puts back the order the last move replaced. */
    fun undoManualMove() {
        val (categoryId, move) = undoableMove ?: return
        undoableMove = null
        appScope.launchIO {
            // A failed move changed nothing, and its failure is already reported.
            val previous = runCatchingCancellable { move.await() }.getOrNull() ?: return@launchIO
            manualOrderLane.withLock { manualOrderRepository.replaceCategory(categoryId, previous) }
        }
    }

    /**
     * Drops a stored Manual order, so the category shows its starting sort again: [categoryId]'s alone from
     * its own sort menu, every Manual category's from the global one (a null [categoryId]).
     */
    private fun resetManualOrder(categoryId: Long?) {
        appScope.launchIO {
            val global = libraryPreferences.sortingMode.get()
            categoryRepository.getUnfiltered()
                .filter { categoryId == null || it.id == categoryId }
                .filter { sortForCategory(it, global).type == LibrarySort.Type.Manual }
                .forEach { manualOrderLane.withLock { manualOrderRepository.replaceCategory(it.id, emptyList()) } }
            undoableMove = null
        }
    }

    private fun resetSort(categoryId: Long) {
        viewModelScope.launchIO {
            val category = categoryRepository.get(categoryId) ?: return@launchIO
            categoryRepository.updateFlags(categoryId, category.flags and CATEGORY_SORT_CUSTOMIZED.inv())
        }
    }

    // Category collapse, library-wide rather than per provider: a collapsed category is one row in one
    // list, and a dynamic group is one bucket holding both content types under All, so the collapse
    // belongs to the row and not to whichever chip is filtering the view. Both
    // sets are persisted, and the tab reads them back through [display].

    fun toggleDefaultCategoryCollapse(headerKey: String) {
        reikaiLibraryPreferences.toggleCategoryCollapsed(headerKey)
    }

    fun toggleDynamicCategoryCollapse(headerKey: String) {
        reikaiLibraryPreferences.toggleDynamicCategoryCollapsed(headerKey)
    }

    fun toggleAllCategoriesCollapsed(buckets: List<LibraryBucket>) {
        reikaiLibraryPreferences.toggleAllCategoriesCollapsed(buckets)
    }

    /** The hopper's resting side, library-wide like the collapse above, so written here and not on a model. */
    fun setHopperGravity(value: Int) {
        reikaiLibraryPreferences.hopperGravity.set(value)
    }

    /**
     * Switch the chip, which drops the selection through [EntrySelection.afterChipFlip]. Leaving All for
     * Manga clears it too, by decision, rather than keeping the manga part.
     */
    fun setContentType(type: ContentType) {
        // Read from the preference, not [contentType], whose change event lags the write.
        val shown = reikaiLibraryPreferences.libraryContentType.get()
        selectionStore.update { EntrySelection.afterChipFlip(it, shown, type) }
        // One search for the library, as Recents and Browse have. The field keeps its text across the
        // flip, so the view flipped to must filter by it rather than by a query left on its own model.
        val query = providersFor(shown).firstOrNull()?.state?.value?.searchQuery
        reikaiLibraryPreferences.libraryContentType.set(type)
        search(type, query)
    }

    // Per-type verbs the view dispatches for whatever the chip is showing.

    /** Start a library update, returning true when any provider started one. Under All, one
     *  side's update already running must not report the other's fresh start as already-running. */
    suspend fun refresh(contentType: ContentType, category: Category?): Boolean =
        providersFor(contentType).map { it.refresh(category) }.any { it }

    /**
     * A random entry from [bucketKey], or the whole library when null, drawn from the assembled list.
     * Reading the assembly rather than the providers means the pick is from what is actually on screen,
     * so a dynamic group resolves and rows in hidden or emptied categories are excluded.
     *
     * Null when nothing is pickable: no assembly yet, a chip flip the assembly has not caught up with
     * (it lags by one emission), or a key that is not in the current list. The caller shows a snackbar.
     */
    fun randomEntry(contentType: ContentType, bucketKey: String?): EntryId? {
        val current = assembled.value?.takeIf { it.chip == contentType } ?: return null
        if (bucketKey != null) {
            val bucket = current.buckets.find { it.key == bucketKey } ?: return null
            return current.itemsFor(bucket).randomOrNull()?.entryId
        }
        // Distinct: an entry in several categories appears in several buckets, and without this it
        // would be that many times likelier to come up.
        return current.buckets
            .flatMap { current.itemsFor(it) }
            .distinctBy { it.entryId }
            .randomOrNull()
            ?.entryId
    }

    // Selection. Every op that needs to know what is on screen takes the category's entries in display
    // order, so the engine never has to resolve rows itself and stays free of per-type lookups.

    /** Runs [verb] on the selection and records which bucket, if any, the next range measures in. */
    private fun select(bucketKey: String? = null, verb: (SelectionState<EntryId>) -> SelectionState<EntryId>) {
        val next = selectionStore.update(verb)
        lastSelectionBucket = bucketKey.takeIf { next.selection.isNotEmpty() }
    }

    fun clearSelection() = select { EntrySelection.clear() }

    fun toggleSelection(bucketKey: String, entry: EntryId) = select(bucketKey) { EntrySelection.toggle(it, entry) }

    /**
     * Select every entry between [entry] and the last selected one, within one bucket. A long press in
     * a different bucket has no usable anchor, because a range that spanned two categories would pick
     * up rows the user never saw between them, so it selects [entry] alone.
     */
    fun toggleRangeSelection(bucketKey: String, entry: EntryId, ordered: List<EntryId>) = select(bucketKey) {
        val from = it.takeIf { lastSelectionBucket == bucketKey } ?: SelectionState(it.selection)
        EntrySelection.rangeOrToggle(from, entry, ordered)
    }

    fun selectAll(ordered: List<EntryId>) = select { EntrySelection.selectAll(it, ordered) }

    /** Select every entry in one category, or deselect them when all are already selected. */
    fun selectAllInCategory(ordered: List<EntryId>) = select { EntrySelection.toggleBlock(it, ordered) }

    fun invertSelection(ordered: List<EntryId>) = select { EntrySelection.invert(it, ordered) }

    // Bulk actions. Each is handed to every provider in the view, which narrows it to its own entries,
    // so one call covers a selection spanning both content types.

    fun markReadSelection(contentType: ContentType, read: Boolean) =
        dispatchAndClear(contentType) { it.markReadSelection(selection.value, read) }

    fun performDownloadAction(contentType: ContentType, action: DownloadAction) {
        // Skip providers whose part of the selection cannot download: forwarding anyway would queue
        // downloads for entries the action button was hidden for.
        val selection = selection.value
        providersFor(contentType)
            .downloading(selection)
            .forEach { it.performDownloadAction(selection, action) }
        clearSelection()
    }

    /** The providers owning part of [entries] with no local entry in it, which has nothing to download. */
    private fun List<LibraryProvider>.downloading(entries: Set<EntryId>): List<LibraryProvider> =
        owning(entries).filterNot { it.containsLocal(entries) }

    /** The reader at [item]'s next chapter for its Continue reading button; null when there is none. */
    suspend fun resumeIntent(item: LibraryItem) = libraryResume.intent(context, item)

    /** Hides the selection's series from the library view, on the app scope as every library write is. */
    fun hideSelection() {
        val entries = selection.value
        clearSelection()
        appScope.launchIO { hideSeries.hide(entries) }
    }

    fun mergeSelection(contentType: ContentType) {
        if (!canMergeSelection()) return
        dispatchAndClear(contentType) { it.mergeSelection(selection.value) }
    }

    /**
     * Whether Merge takes the selection: grouping on, and two or more entries of one type. A merge group
     * is per content type, so a mixed gesture would silently write two groups; with grouping off the
     * manager refuses the merge and the collapse never marks a row Unmerge could reach.
     */
    fun canMergeSelection(): Boolean {
        val entries = selection.value
        return display.value.reikai.seriesMergingEnabled &&
            entries.size >= 2 &&
            singleContentType(entries.map { it.contentType }) != null
    }

    /** Whether Export takes the selection: novels only, local ones included, whose export can carry a translation. */
    fun canExportSelection(): Boolean = singleContentType(selection.value.map { it.contentType }) == ContentType.NOVELS

    /**
     * Whether Translate takes the selection: a translation for every selected series' type. Whether translation is on
     * and an engine set up the toolbar follows as the details page does (`detailsTranslationSetup`).
     */
    fun canTranslateSelection(contentType: ContentType): Boolean {
        val translations = providersFor(contentType).owning(selection.value).map { it.translation }
        return translations.isNotEmpty() && translations.all { it != null }
    }

    // Counted before it opens, so the dialog says how many chapters a tap would queue, over every type selected
    fun openTranslateDialog(contentType: ContentType) {
        val entries = selection.value
        val translations = providersFor(contentType).owning(entries).mapNotNull { it.translation }
        if (translations.isEmpty()) return
        // Off Main: counting reads every selected series' chapters and what is on the device, and the billing reads
        // whether Check readings' models are here
        viewModelScope.launchIO {
            // One engine that charges is named, and only it is agreed to: a type another engine bills stays held
            val billing = translations.mapNotNull { it.billing }.let { paid ->
                paid.firstOrNull()?.copy(rereads = paid.any { it.rereads })
            }
            val counts = translations.map { it.counts(entries) }
                .reduce { a, b -> TranslateCounts(a.downloaded + b.downloaded, a.notDownloaded + b.notDownloaded) }
            mutableDialog.value = LibraryDialog.Translate(entries, counts, billing)
        }
    }

    /** [agreed] is the engine the dialog named, which alone may charge; a type another engine bills stays held. */
    fun translateEntries(entries: Set<EntryId>, all: Boolean, agreed: Payees?) {
        val live = stillSelected(entries)
        providers.owning(live).forEach { provider ->
            provider.translation?.translate(live, all, agreed) { added ->
                viewModelScope.launch {
                    volumeMoves.snackbarHostState.showSnackbar(queuedMessage(context, added))
                }
            }
        }
    }

    fun unmergeSelection(contentType: ContentType) =
        dispatchAndClear(contentType) { it.unmergeSelection(selection.value) }

    // Dialogs. The selection stays until the dialog resolves, and each dialog carries the entries it was
    // built from, because both dialog composables dismiss before they confirm.

    fun dismissDialog() {
        mutableDialog.value = null
    }

    /**
     * A category must be assignable to *every* content type in the selection, so the lists are intersected
     * rather than merged. Nothing validates `content_type` on either join table, so assigning a manga-only
     * category to a novel would write a row that appears in no picker and that no confirm can remove (the
     * exclude list only ever holds ids the picker showed). A single-type selection intersects one list, so
     * this is exactly the per-type list there.
     */
    fun openChangeCategoryDialog(contentType: ContentType) {
        val entries = selection.value
        val targets = providersFor(contentType).owning(entries)
        if (targets.isEmpty()) return
        viewModelScope.launchIO {
            val assignable = targets
                .map { it.assignableCategories() }
                .reduce { acc, next ->
                    val ids = next.mapTo(HashSet()) { it.id }
                    acc.filter { it.id in ids }
                }
            val ordered = reikaiSortCategories(assignable, reikaiLibraryPreferences.categorySortOrder.get())
            val (common, mix) = categoryDiff(targets.flatMap { it.categoryIdsFor(entries) })
            val initialSelection = ordered.map {
                when (it.id) {
                    in common -> CheckboxState.State.Checked(it)
                    in mix -> CheckboxState.TriState.Exclude(it)
                    else -> CheckboxState.State.None(it)
                }
            }
            mutableDialog.value = LibraryDialog.ChangeCategory(entries, initialSelection)
        }
    }

    fun openDeleteDialog(contentType: ContentType) {
        val entries = selection.value
        val targets = providersFor(contentType).owning(entries)
        if (targets.isEmpty()) return
        mutableDialog.value = LibraryDialog.Delete(
            entries = entries,
            groupedSourceCount = targets.sumOf { it.groupedSourceCount(entries) },
            containsLocal = targets.any { it.containsLocal(entries) },
            offersTranslations = targets.any { it.translation?.isOn == true },
        )
    }

    /** Opens the sheet for the view; [settingsFor] answers every chip since the filter unification. */
    fun openSettingsDialog(
        contentType: ContentType,
        categoryId: Long? = null,
        initialTab: LibrarySettingsTab = LibrarySettingsTab.FILTER,
    ) {
        mutableDialog.value = LibraryDialog.Settings(contentType, categoryId, initialTab)
    }

    // Dialog confirms. Dispatched by the entries' own content types rather than the view's, since the
    // dialog outlives neither the selection nor the chip it was opened from.

    fun setCategories(entries: Set<EntryId>, addCategories: List<Long>, removeCategories: List<Long>) {
        val live = stillSelected(entries)
        providers.owning(live).forEach { it.setCategories(live, addCategories, removeCategories) }
    }

    fun deleteEntries(
        entries: Set<EntryId>,
        deleteFromLibrary: Boolean,
        deleteDownloads: Boolean,
        removeGroupedSources: Boolean,
        deleteTranslations: Boolean,
    ) {
        val live = stillSelected(entries)
        providers.owning(live).forEach {
            it.deleteEntries(live, deleteFromLibrary, deleteDownloads, removeGroupedSources)
            if (deleteTranslations) {
                it.translation?.deleteTranslations(live) {
                    viewModelScope.launch {
                        volumeMoves.snackbarHostState.showSnackbar(
                            context.stringResource(MR.strings.translation_delete_failed),
                        )
                    }
                }
            }
        }
    }

    /**
     * The entries a confirm may act on: those a dialog was opened with that the selection still holds.
     * A dialog carries the set it was opened with, and the prune cannot reach a captured copy, so an
     * entry the library dropped while the dialog sat open would otherwise still be deleted or refiled.
     */
    private fun stillSelected(entries: Set<EntryId>): Set<EntryId> =
        entries.intersect(selection.value)

    /** Any selected entry is a merge group; drives the bulk Unmerge action. */
    fun selectionContainsMerged(contentType: ContentType): Boolean =
        providersFor(contentType).any { it.containsMerged(selection.value) }

    /** Whether Combine as volumes takes the selection: two or more local series of one type, none merged. */
    fun canCombineSelection(contentType: ContentType): Boolean {
        val entries = selection.value
        if (singleContentType(entries.map { it.contentType }) == null) return false
        return entries.size >= 2 && !selectionContainsMerged(contentType) && selectionAllLocal(contentType)
    }

    /** Whether every selected entry is a local series, whose files are on the device already. */
    fun selectionAllLocal(contentType: ContentType): Boolean {
        val entries = selection.value
        val providers = providersFor(contentType).owning(entries)
        return entries.isNotEmpty() && entries.all { entry -> providers.any { it.containsLocal(setOf(entry)) } }
    }

    fun openCombineDialog() {
        val entries = selection.value
        val type = singleContentType(entries.map { it.storedType }) ?: return
        appScope.launchIO {
            val series = combineLocalVolumes.series(type, entries.map { it.rawId })
            val canOrganize = series.all { combineLocalVolumes.canOrganize(type, it) }
            withUIContext { mutableDialog.value = LibraryDialog.CombineVolumes(type, entries, series, canOrganize) }
        }
    }

    /** Combines the dialog's series into [kept]; the move outlives the screen, as every library write does. */
    suspend fun combineVolumes(dialog: LibraryDialog.CombineVolumes, kept: CombinableSeries): LocalVolumeMove? {
        if (stillSelected(dialog.entries).size != dialog.entries.size) return null
        clearSelection()
        return combineLocalVolumes.combine(dialog.type, kept, dialog.series - kept)
    }

    /** The bulk Download action applies when ANY provider's part of the selection can download,
     *  so a mixed local-manga + novel selection keeps the action; dispatch skips the rest. */
    fun canDownloadSelection(contentType: ContentType): Boolean =
        providersFor(contentType).downloading(selection.value).isNotEmpty()

    private fun dispatchAndClear(contentType: ContentType, action: (LibraryProvider) -> Unit) {
        providersFor(contentType).forEach(action)
        clearSelection()
    }
}

/**
 * What the assembly reads from the providers, narrowed to those [chip] shows. Every provider stays
 * subscribed, so a chip swap finds the other warm, but a hidden one's emissions stop here: a download
 * tick on the type the chip hides used to re-sort and re-render the visible list.
 */
internal fun activeAssemblyInputs(
    chip: Flow<ContentType>,
    providers: List<LibraryProvider>,
): Flow<ActiveAssemblyInputs> = combine(
    chip,
    combine(providers.map { it.assemblyInputs() }) { it.toList() },
) { type, inputs ->
    ActiveAssemblyInputs(
        chip = type,
        perProvider = inputs.mapIndexed { i, input -> input.takeIf { type.includes(providers[i].contentType) } },
    )
}.distinctUntilChanged()

// Only what the assembly consumes from a provider's state: the query (the search-forces-counts rule),
// the overlay key (the display read applies the custom-info overlay, so an edit must repaint) and the
// track key (the tracker-score sort and the tracking-status groups read tracks on demand). Taking the
// whole state re-ran the full bucket-and-sort on every state tick, page swipes and loading flags included.
private fun LibraryProvider.assemblyInputs(): Flow<ProviderAssemblyInputs> = combine(
    rows,
    state.map { it.searchQuery to it.overlayKey }.distinctUntilChanged(),
    trackKey,
) { rows, (query, _), _ -> ProviderAssemblyInputs(rows, query) }

/**
 * One provider's inputs, with identity equality on purpose: every source above is already distinct,
 * so a new instance means one of them changed, the overlay or track key included, which the fields do
 * not hold. A data class would compare whole row lists and drop an overlay or a track edit.
 */
internal class ProviderAssemblyInputs(val rows: List<LibraryItem>?, val searchQuery: String?)

/** [perProvider] is aligned with the engine's providers, null for one [chip] hides. */
internal data class ActiveAssemblyInputs(val chip: ContentType, val perProvider: List<ProviderAssemblyInputs?>)

private fun manualPositionsByCategory(positions: List<ManualOrderPosition>): Map<Long, Map<EntryId, Long>> =
    positions.groupBy { it.categoryId }.mapValues { (_, rows) ->
        rows.associate { row -> EntryId.of(row.contentType, row.entryId) to row.position }
    }
