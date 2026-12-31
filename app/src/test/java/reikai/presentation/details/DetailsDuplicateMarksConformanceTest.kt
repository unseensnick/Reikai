package reikai.presentation.details

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.manga.model.downloadedFilter
import eu.kanade.tachiyomi.ui.manga.mangaDetailsModel
import exh.debug.DebugToggles
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.hiddenChapterKey
import reikai.domain.library.StoredType
import reikai.domain.manga.MangaPreferences
import reikai.domain.merge.ReconcileMergedChapters
import reikai.domain.novel.model.NovelChapterFlags
import reikai.presentation.reader.NovelReaderViewModelHarness
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.TriState
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.manga.model.Manga

/**
 * The details list marks copies over the chapters before its filters, as the reader skips them, so a copy the
 * unread filter leaves out still marks the one shown. Pinned once over both types.
 */
class DetailsDuplicateMarksConformanceTest {

    interface Probe {
        suspend fun copies(scope: TestScope, exclude: Boolean): Map<Long, List<Long>>?
    }

    @BeforeEach
    fun setUp() {
        virtualDispatchers(UnconfinedTestDispatcher())
        mockkStatic(DOWNLOADED_FILTER_FILE)
        every { any<Manga>().downloadedFilter(any()) } returns TriState.DISABLED
        mockkObject(DebugToggles.ENABLE_EXH_ROOT_REDIRECT)
        every { DebugToggles.ENABLE_EXH_ROOT_REDIRECT.enabled } returns DebugToggles.ENABLE_EXH_ROOT_REDIRECT.default
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
        resetVirtualDispatchers()
    }

    @ParameterizedTest(name = "{0}, exclude group {1}")
    @MethodSource("probes")
    fun `only the unread filter can leave a badge on a lone copy`(probe: Probe, exclude: Boolean) = runTest {
        // Chapter 1's read copy still counts. The invisible second volume vetoes the bare 5,
        // and the invisible copy of 6 cannot enter the editor beside its visible counterpart.
        val copies = checkNotNull(probe.copies(this, exclude))
        copies.keys shouldBe setOf(1L, 2L)
        copies.values.forEach { it.toSet() shouldBe setOf(1L, 2L) }
    }

    companion object {
        private const val DOWNLOADED_FILTER_FILE = "eu.kanade.domain.manga.model.MangaKt"

        @JvmStatic
        fun probes() = listOf(MangaProbe(), NovelProbe()).flatMap { probe ->
            listOf(false, true).map { exclude -> org.junit.jupiter.params.provider.Arguments.of(probe, exclude) }
        }

        private data class Row(val number: Int, val group: String, val name: String = "Chapter $number")

        private val chapters = listOf(
            Row(1, "a"),
            Row(1, "b"),
            Row(5, "a", "Vol 1 Ch 5"),
            Row(5, "c", "Vol 2 Ch 5"),
            Row(5, "b"),
            Row(6, "a"),
            Row(6, "c"),
        )

        private fun hidden(source: String) = setOf(4, 7).mapTo(HashSet()) { hiddenChapterKey(source, "/chapter/$it") }

        private suspend fun EntryDetailsBehavior.copiesAfterFilter(
            exclude: Boolean,
            excludeGroup: (Set<String>) -> Unit,
        ): Map<Long, List<Long>>? {
            if (exclude) {
                val _ = loadedWhere { it.chapters.items.filterIsInstance<EntryChapterListItem.Chapter>().size == 6 }
                excludeGroup(setOf("c"))
            }
            return loadedWhere {
                it.chapters.duplicates != null && it.chapters.items.filterIsInstance<EntryChapterListItem.Chapter>()
                    .map { row -> row.chapterNumber }.sorted() == listOf(1.0, 5.0, 5.0, 6.0)
            }.chapters.duplicates?.copies
        }

        /** A marking with "Show duplicate chapters the reader skips" and the reader's skip both on. */
        fun showingDuplicates(type: StoredType): DuplicateMarking {
            val store = InMemoryPreferenceStore()
            val scope = CoroutineScope(Dispatchers.Unconfined)
            return DuplicateMarking(
                type,
                InMemoryChapterCopyMarks(),
                store.getBoolean("show_skipped_duplicates", true),
                store.getBoolean("skip_dupe", true),
                scope,
                scope,
                ReconcileMergedChapters(mockk(relaxed = true), emptySet()),
                reread = {},
                offerUndo = { false },
            )
        }

        suspend fun EntryDetailsBehavior.loadedWhere(
            ready: (EntryDetailsScreenState.Loaded) -> Boolean,
        ): EntryDetailsScreenState.Loaded = withTimeout(30_000) {
            state.filterIsInstance<EntryDetailsScreenState.Loaded>().first(ready)
        }
    }

    class MangaProbe : Probe {
        override fun toString() = "manga"

        override suspend fun copies(scope: TestScope, exclude: Boolean): Map<Long, List<Long>>? {
            val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
            Database.Schema.create(driver).await()
            val database = DatabaseBindings.providesDatabase(driver)
            driver.execute(
                null,
                "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, state_initialized, " +
                    "user_reader_flags, user_chapter_flags, state_cover_last_modified, user_favorite_at, " +
                    "remote_update_strategy, state_chapter_next_update, state_chapter_fetch_interval, user_notes, " +
                    "remote_memo) VALUES (1, 1, '/manga', 'Title', 0, 1, 0, ${Manga.CHAPTER_SHOW_UNREAD}, 0, 1, 0, " +
                    "0, 0, '', '{}')",
                0,
            ).await()
            chapters.forEachIndexed { index, (number, group, name) ->
                val id = index + 1
                driver.execute(
                    null,
                    "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_scanlator, user_read, " +
                        "user_bookmark, user_last_page_read, remote_chapter_number, remote_order, state_date_fetch, " +
                        "remote_date_upload, remote_memo, remote_scanlators) " +
                        "VALUES ($id, 1, '/chapter/$id', '$name', '$group', " +
                        "${if (id == 1) 1 else 0}, 0, 0, $number, $id, 0, 0, '{}', json_array('$group'))",
                    0,
                ).await()
            }
            val prefs = EmittingPreferenceStore()
            if (!exclude) MangaPreferences(prefs).hiddenChapters().set(hidden("1"))
            val store = ViewModelStore()
            val model = mangaDetailsModel(
                1L,
                MangaRepositoryImpl(database),
                ChapterRepositoryImpl(database),
                longArrayOf(1L),
                prefs = prefs,
            ).also { store.put("manga", it) }
            return try {
                val adapter = MangaEntryAdapter(
                    model,
                    mockk(relaxed = true),
                    showingDuplicates(StoredType.MANGA),
                    noVolumePicking(),
                    noTagAliases(),
                )
                adapter.copiesAfterFilter(exclude, model::setExcludedScanlators)
            } finally {
                val job = model.viewModelScope.coroutineContext.job
                store.clear()
                job.join()
                driver.close()
            }
        }
    }

    class NovelProbe : Probe {
        override fun toString() = "novel"

        override suspend fun copies(scope: TestScope, exclude: Boolean): Map<Long, List<Long>>? =
            NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
                val novelId = harness.novel(harness.source("alpha"))
                chapters.forEachIndexed { index, (number, group, name) ->
                    harness.chapter(
                        novelId,
                        number.toDouble(),
                        read = index == 0,
                        url = "/chapter/${index + 1}",
                        sourceOrder = index.toLong(),
                        scanlator = group,
                        name = name,
                    )
                }
                if (!exclude) harness.novelPreferences.hiddenChapters().set(hidden("alpha"))
                harness.novelPreferences.defaultChapterFilterUnread().set(NovelChapterFlags.SHOW_UNREAD)
                val model = harness.openDetails(novelId)
                val adapter = NovelEntryAdapter(
                    model,
                    mockk(relaxed = true),
                    showingDuplicates(StoredType.NOVELS),
                    noVolumePicking(),
                    noTagAliases(),
                )
                adapter.copiesAfterFilter(exclude, model::setExcludedScanlators)
            }
    }
}
