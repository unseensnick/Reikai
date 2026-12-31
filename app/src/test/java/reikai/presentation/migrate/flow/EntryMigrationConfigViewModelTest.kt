package reikai.presentation.migrate.flow

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.domain.library.ContentType
import reikai.presentation.migrate.PickMember

/**
 * The source selection: which sources a migration opens with, and what its order writes leave saved.
 * Both are read by the flow long after this screen is gone, so a wrong answer here is invisible
 * until a search runs on the wrong sources.
 */
class EntryMigrationConfigViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @BeforeEach
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    /** Only the source-selection half of the seam; the rest of the flow has its own fake. */
    private class SourceAdapter(
        private val sources: List<MigrationSourceUi>,
        private var saved: List<String> = emptyList(),
        private val pinned: Set<String> = emptySet(),
    ) : MigrationFlowAdapter {
        val writes = mutableListOf<List<String>>()
        var tuning: MigrationTuning? = null

        override val contentType = ContentType.MANGA

        override suspend fun enabledSources() = sources

        override fun savedSelection() = saved

        override fun persistSelection(keys: List<String>) {
            writes += keys
            saved = keys
        }

        override fun pinnedKeys() = pinned
        override suspend fun mergeGroupMembers(ids: List<Long>): List<PickMember> = emptyList()
        override suspend fun sourceDisplayName(sourceKey: String) = sourceKey
        override fun favorites(sourceKey: String): Flow<List<MigrationFavorite>> = flowOf(emptyList())
        override fun readTuning() = MigrationTuning()
        override fun persistTuning(tuning: MigrationTuning) {
            this.tuning = tuning
        }
        override suspend fun loadEntries(ids: List<Long>): List<MigrationEntry> = emptyList()

        override suspend fun suggest(
            entry: MigrationEntry,
            sourceKey: String,
            tuning: MigrationTuning,
        ): MigrationCandidate? = null

        override suspend fun candidates(
            entry: MigrationEntry,
            query: String,
            sourceKey: String,
        ): List<MigrationCandidate> = emptyList()

        override suspend fun resolve(candidate: MigrationCandidate): ResolvedTarget? = null
        override suspend fun peekCounts(candidate: MigrationCandidate): MigrationCandidate? = null
        override suspend fun storedCandidate(id: Long): MigrationCandidate? = null
        override suspend fun previewChapters(pairs: List<Pair<MigrationEntry, MigrationCandidate>>) =
            error("Configuration never previews chapters")
        override fun savedFlags(): Set<MigrationDataFlag> = emptySet()
        override fun persistFlags(flags: Set<MigrationDataFlag>) = Unit
        override suspend fun applicableFlags(entries: List<MigrationEntry>): Set<MigrationDataFlag> = emptySet()

        override suspend fun migrate(
            entry: MigrationEntry,
            target: MigrationCandidate,
            replace: Boolean,
            flags: Set<MigrationDataFlag>,
            targetJustSynced: Boolean,
        ) = Unit
    }

    private fun model(adapter: SourceAdapter) = EntryMigrationConfigViewModel(adapter, dispatcher)

    private fun source(key: String, name: String = key.uppercase(), lang: String = "en") =
        MigrationSourceUi(key, name, lang, MigrationSourceIcon.NovelUrl(null))

    @Test
    fun `two edits leave the screen's own order saved`() = runTest(dispatcher.scheduler) {
        val adapter = SourceAdapter(sources = listOf("a", "b", "c").map { source(it) }, saved = listOf("a", "b", "c"))
        val model = model(adapter)
        advanceUntilIdle()

        model.toggleSelection("a")
        model.toggleSelection("b")

        model.state.value.selected.map { it.key } shouldBe listOf("c")
        adapter.writes.last() shouldBe listOf("c")
    }

    // Continue replaces this screen and the next one reads what is saved, so nothing may wait on a dispatch.

    @Test
    fun `an edit is saved before the screen can be left`() = runTest(dispatcher.scheduler) {
        val adapter = SourceAdapter(sources = listOf("a", "b").map { source(it) }, saved = listOf("a", "b"))
        val model = model(adapter)
        advanceUntilIdle()

        model.toggleSelection("a")

        adapter.writes.last() shouldBe listOf("b")
    }

    @Test
    fun `a search option is saved before the screen can be left`() = runTest(dispatcher.scheduler) {
        val adapter = SourceAdapter(sources = listOf(source("a")))
        val model = model(adapter)
        advanceUntilIdle()

        model.applyTuning(MigrationTuning(deepSearch = true))

        adapter.tuning shouldBe MigrationTuning(deepSearch = true)
    }

    @Test
    fun `a source handed back keeps the order it opened in`() = runTest(dispatcher.scheduler) {
        val adapter = SourceAdapter(
            sources = listOf(source("en-x", name = "X", lang = "en"), source("ja-x", name = "X", lang = "ja")),
            saved = listOf("ja-x"),
        )
        val model = model(adapter)
        advanceUntilIdle()

        model.selectNone()

        model.state.value.available.map { it.key } shouldBe listOf("en-x", "ja-x")
    }
}
