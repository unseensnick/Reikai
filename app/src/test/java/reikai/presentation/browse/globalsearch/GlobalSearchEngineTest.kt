package reikai.presentation.browse.globalsearch

import eu.kanade.domain.source.service.SourcePreferences
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.domain.library.ContentType
import reikai.domain.source.ReikaiSourcePreferences
import reikai.domain.source.SourceKey
import reikai.presentation.browse.catalogue.EntryBrowseRow
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers

/**
 * Global search remembers which sources it last covered, and says why a finished search shows nothing
 * rather than leaving a blank screen.
 */
class GlobalSearchEngineTest {

    private val dispatcher = StandardTestDispatcher()
    private val store = EmittingPreferenceStore()
    private val preferences = ReikaiSourcePreferences(store)

    /** Answers with one source under All and none under Pinned, recording the filter it was asked for. */
    private class FakeProvider(private val listing: suspend () -> Unit = {}) : GlobalSearchProvider {
        val searched = mutableListOf<String>()
        val asked = mutableListOf<SearchSourceFilter>()
        override val contentType = ContentType.MANGA
        override suspend fun sources(filter: SearchSourceFilter): List<BrowseSearchRow> {
            asked += filter
            listing()
            return if (filter == SearchSourceFilter.All) listOf(row()) else emptyList()
        }
        override suspend fun search(row: BrowseSearchRow, query: String): List<EntryBrowseRow> {
            searched += query
            return emptyList()
        }
    }

    // The engine searches on IO, which this puts on the test scheduler beside Main.
    @BeforeEach
    fun setUp() {
        virtualDispatchers(dispatcher)
    }

    @AfterEach
    fun tearDown() {
        resetVirtualDispatchers()
    }

    private fun engine(
        provider: GlobalSearchProvider = FakeProvider(),
        initial: SearchSourceFilter? = null,
        scoped: ContentType? = null,
    ) = GlobalSearchEngine(listOf(provider), "query", scoped, initial, preferences, SourcePreferences(store))

    @Test
    fun `a search scoped to a hidden type runs the shown type`() = runTest(dispatcher) {
        preferences.shownContent.set(ContentType.NOVELS)

        engine(scoped = ContentType.MANGA).state.first { it.searched }.contentType shouldBe ContentType.NOVELS
    }

    /** The tab row hides itself then, so a search left on Novels must move to the type still shown. */
    @Test
    fun `hiding the search's type while the screen is open moves it to the shown type`() = runTest(dispatcher) {
        preferences.browseContentType.set(ContentType.NOVELS)
        val engine = engine()
        engine.state.first { it.searched }

        preferences.shownContent.set(ContentType.MANGA)

        engine.state.first { it.contentType == ContentType.MANGA }.contentType shouldBe ContentType.MANGA
    }

    @Test
    fun `a search opens on the sources last chosen`() = runTest(dispatcher) {
        preferences.globalSearchSourceFilter.set(SearchSourceFilter.All)
        val provider = FakeProvider()
        engine(provider).state.first { it.searched }
        provider.asked.first() shouldBe SearchSourceFilter.All
    }

    @Test
    fun `an unscoped search, as Browse opens it, starts on the Browse content type`() = runTest(dispatcher) {
        preferences.browseContentType.set(ContentType.NOVELS)
        engine().state.first { it.searched }.contentType shouldBe ContentType.NOVELS
    }

    @Test
    fun `choosing the sources remembers them for the next search`() = runTest(dispatcher) {
        engine().setSourceFilter(SearchSourceFilter.All)
        preferences.globalSearchSourceFilter.get() shouldBe SearchSourceFilter.All
    }

    @Test
    fun `a deep link's sources apply to that search`() = runTest(dispatcher) {
        val provider = FakeProvider()
        engine(provider, initial = SearchSourceFilter.All).state.first { it.searched }
        provider.asked.first() shouldBe SearchSourceFilter.All
    }

    /** A plugin that failed to load is tried again as the sources are listed, which can take seconds. */
    @Test
    fun `a source change while a new query lists its sources searches them for that query`() = runTest(dispatcher) {
        var slow = false
        val provider = FakeProvider { if (slow) delay(1_000) }
        val engine = engine(provider, initial = SearchSourceFilter.All)
        engine.state.first { it.searched && it.progress == it.total }
        slow = true

        engine.updateQuery("other")
        engine.search("other")
        engine.setContentType(ContentType.MANGA)
        advanceUntilIdle()

        provider.searched shouldBe listOf("query", "other")
    }

    @Test
    fun `a deep link's sources are not remembered`() = runTest(dispatcher) {
        engine(initial = SearchSourceFilter.All).state.first { it.searched }
        preferences.globalSearchSourceFilter.get() shouldBe SearchSourceFilter.PinnedOnly
    }

    /** The tab row fires again on the tab already shown, which must not read as a flip that drops a selection. */
    @Test
    fun `re-selecting the tab shown is not a change`() = runTest(dispatcher) {
        preferences.browseContentType.set(ContentType.MANGA)
        val engine = engine().also { it.state.first { state -> state.searched } }

        engine.setContentType(ContentType.MANGA) shouldBe false
    }

    @Test
    fun `choosing another tab is a change`() = runTest(dispatcher) {
        preferences.browseContentType.set(ContentType.MANGA)
        val engine = engine().also { it.state.first { state -> state.searched } }

        engine.setContentType(ContentType.NOVELS) shouldBe true
    }

    @Test
    fun `nothing pinned to search says so`() {
        GlobalSearchEngine.State(query = "q", searched = true).emptyReason shouldBe
            GlobalSearchEngine.EmptyReason.NoPinnedSources
    }

    @Test
    fun `no source at all under All is not blamed on pinning`() {
        GlobalSearchEngine.State(query = "q", sourceFilter = SearchSourceFilter.All, searched = true)
            .emptyReason shouldBe null
    }

    @Test
    fun `every source answering empty with has-results on says no results`() {
        GlobalSearchEngine.State(
            query = "q",
            searched = true,
            onlyShowHasResults = true,
            rows = listOf(row(EntrySearchState.Success(emptyList()))),
        ).emptyReason shouldBe GlobalSearchEngine.EmptyReason.NoResults
    }

    @Test
    fun `sources still searching are not reported empty yet`() {
        GlobalSearchEngine.State(query = "q", searched = true, onlyShowHasResults = true, rows = listOf(row()))
            .emptyReason shouldBe null
    }

    @Test
    fun `a search not started yet is not reported empty`() {
        GlobalSearchEngine.State(query = "q").emptyReason shouldBe null
    }

    @Test
    fun `a blank query is not reported empty`() {
        GlobalSearchEngine.State(query = "", searched = true).emptyReason shouldBe null
    }

    private companion object {
        fun row(state: EntrySearchState = EntrySearchState.Loading) = BrowseSearchRow(
            key = SourceKey.Manga(1L),
            name = "Site",
            lang = "en",
            isPinned = true,
            state = state,
            source = Unit,
        )
    }
}
