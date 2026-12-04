package reikai.presentation.browse.catalogue

import androidx.lifecycle.viewModelScope
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceViewModel
import exh.source.ExhPreferences
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.novel.FavoritedNovels
import reikai.domain.source.ReikaiSourcePreferences
import reikai.novel.source.NovelFilterState
import reikai.novel.source.NovelFilters
import reikai.novel.source.NovelSource
import reikai.novel.source.NovelSourceManager
import reikai.presentation.browse.BulkFavoriteViewModel
import reikai.presentation.browse.EntryBulkFavoriteViewModel
import reikai.presentation.novel.browse.NovelBrowseViewModel
import reikai.presentation.novel.browse.NovelBulkFavoriteViewModel
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.resetVirtualDispatchers
import reikai.util.restubDefaultDispatcher
import reikai.util.testAppScope
import reikai.util.virtualDispatchers
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.service.SourceManager

/**
 * Saved searches and filter sheets round-trip through both catalogue adapters.
 */
class SavedSearchConformanceTest {

    private val dispatcher = StandardTestDispatcher()

    @BeforeEach
    fun setUp() {
        virtualDispatchers(dispatcher)
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `an applied saved search is what the filter sheet holds`(probe: SavedSearchProbe) = runTest {
        probe.withCatalogue { behavior ->
            probe.applyFromSheet("saved")
            val saved = behavior.captureSearch().filtersJson
            probe.applyFromSheet("changed since")

            behavior.applySearch(null, saved)
            behavior.applyFilters()

            behavior.captureSearch().filtersJson shouldBe saved
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `resetting and dismissing the filter sheet keeps the visible results filters when saving`(
        probe: SavedSearchProbe,
    ) = runTest {
        probe.withCatalogue { behavior ->
            probe.applyFromSheet("saved")
            behavior.search("series")
            val expected = behavior.captureSearch()
            expected.query shouldBe "series"
            expected.filtersJson shouldNotBe null

            behavior.openFilterSheet()
            behavior.resetFilters()
            behavior.dismissDialog()

            behavior.captureSearch() shouldBe expected
        }
    }

    // A filters-only search must not run against whatever the reader had typed before applying it.
    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a saved search with no query clears the typed one`(probe: SavedSearchProbe) = runTest {
        probe.withCatalogue { behavior ->
            probe.applyFromSheet("saved")
            val saved = behavior.captureSearch().filtersJson
            behavior.search("shadow")

            behavior.applySearch(null, saved)

            behavior.captureSearch().query shouldBe null
        }
    }

    private suspend fun SavedSearchProbe.withCatalogue(block: (EntryBrowseBehavior) -> Unit) {
        val behavior = open()
        try {
            block(behavior)
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    companion object {
        @JvmStatic
        fun probes() = listOf(MangaSavedSearchProbe(), NovelSavedSearchProbe())
    }
}

/** A text filter built fresh per call, as a source builds its list. */
private class AuthorFilter : Filter.Text("Author")

/** One catalogue, opened through its adapter, whose filter sheet the test can fill in and apply. */
interface SavedSearchProbe {
    val scope: CoroutineScope
    suspend fun open(): EntryBrowseBehavior

    /** What typing [author] into the sheet and tapping its Filter button does. */
    fun applyFromSheet(author: String)
}

private class MangaSavedSearchProbe : SavedSearchProbe {

    override fun toString() = "manga"

    private lateinit var model: BrowseSourceViewModel

    override val scope: CoroutineScope get() = model.viewModelScope

    override suspend fun open(): EntryBrowseBehavior {
        val store = EmittingPreferenceStore()
        val source = mockk<CatalogueSource>(relaxed = true) {
            every { id } returns 1L
            every { getFilterList() } answers { FilterList(AuthorFilter()) }
        }
        val sourceManager = mockk<SourceManager>(relaxed = true) {
            coEvery { getOrStub(1L) } returns source
        }
        restubDefaultDispatcher()
        model = BrowseSourceViewModel(
            appScope = testAppScope(),
            sourceId = 1L,
            listingQuery = mangaListingQuery(startLatest = false, initialQuery = null),
            sourceManager = sourceManager,
            sourcePreferences = SourcePreferences(store),
            libraryPreferences = LibraryPreferences(store),
            getRemoteManga = mockk(relaxed = true),
            getManga = mockk(relaxed = true),
            getIncognitoState = mockk(relaxed = true),
            reikaiSourcePreferences = ReikaiSourcePreferences(store),
            mangaLibraryAdder = mockk(relaxed = true),
            getFlatMetadataById = mockk(relaxed = true),
            exhPreferences = ExhPreferences(store),
        )
        model.state.first { it.source != null }
        val bulk = mockk<BulkFavoriteViewModel> {
            every { state } returns MutableStateFlow(EntryBulkFavoriteViewModel.State())
        }
        return MangaBrowseAdapter(model, bulk, model.viewModelScope)
    }

    override fun applyFromSheet(author: String) {
        val filters = model.state.value.filters
        (filters.single() as Filter.Text).state = author
        model.setFilters(filters)
        model.search(filters = model.state.value.filters)
    }
}

private class NovelSavedSearchProbe : SavedSearchProbe {

    override fun toString() = "novels"

    private lateinit var model: NovelBrowseViewModel

    override val scope: CoroutineScope get() = model.viewModelScope

    override suspend fun open(): EntryBrowseBehavior {
        val store = EmittingPreferenceStore()
        val source = mockk<NovelSource>(relaxed = true) {
            every { id } returns SOURCE_ID
            every { filters } returns NovelFilters.FilterListSchema { FilterList(AuthorFilter()) }
        }
        // Stubbed off the mock: `get` inside a mockk block binds to MockK's own dynamic-call helper.
        val manager = mockk<NovelSourceManager>(relaxed = true)
        coEvery { manager.get(SOURCE_ID) } returns source
        restubDefaultDispatcher()
        model = NovelBrowseViewModel(
            appScope = testAppScope(),
            sourceId = SOURCE_ID,
            initialQuery = "",
            startLatest = false,
            installer = mockk(relaxed = true),
            manager = manager,
            novelRepository = mockk(relaxed = true) {
                every { getFavoritedKeysAsFlow() } returns flowOf(FavoritedNovels.None)
            },
            libraryAdder = mockk(relaxed = true),
            reikaiSourcePreferences = ReikaiSourcePreferences(store),
            sourcePreferences = SourcePreferences(store),
            getIncognitoState = mockk(relaxed = true),
            libraryPreferences = LibraryPreferences(store),
        )
        model.state.first { it.source != null }
        val bulk = mockk<NovelBulkFavoriteViewModel> {
            every { state } returns MutableStateFlow(EntryBulkFavoriteViewModel.State())
        }
        return NovelBrowseAdapter(model, bulk, SOURCE_ID, model.viewModelScope)
    }

    override fun applyFromSheet(author: String) {
        val filters = (model.state.value.filterDraft as NovelFilterState.Filters).list
        (filters.single() as Filter.Text).state = author
        model.setFilters(filters)
        model.applyFilters()
    }

    private companion object {
        const val SOURCE_ID = "src"
    }
}
