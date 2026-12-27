package reikai.presentation.details

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.manga.model.downloadedFilter
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.getNameForMangaInfo
import eu.kanade.tachiyomi.ui.manga.mangaDetailsModel
import eu.kanade.tachiyomi.ui.manga.seedManga
import exh.debug.DebugToggles
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.chapter.hiddenChapterKey
import reikai.domain.chapter.hiding
import reikai.domain.chapter.launchChangeHidden
import reikai.domain.library.ContentType
import reikai.domain.manga.MangaPreferences
import reikai.domain.merge.ChapterUnit
import reikai.presentation.reader.NovelReaderViewModelHarness
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.TriState
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.manga.model.Manga
import kotlin.time.Instant

/**
 * Hiding a chapter in a merged series' All list hides every source's copy of it, so it stays hidden when another
 * source comes to lead, and unhiding it there brings every copy back. Under a source chip it hides that copy. Through each type's real details model.
 */
class MergedHideConformanceTest {

    @BeforeEach
    fun setUp() {
        virtualDispatchers(UnconfinedTestDispatcher())
        // Both read through Injekt in production; held at their shipped defaults.
        mockkStatic(DOWNLOADED_FILTER_FILE)
        every { any<Manga>().downloadedFilter(any()) } returns TriState.DISABLED
        mockkObject(DebugToggles.ENABLE_EXH_ROOT_REDIRECT)
        every { DebugToggles.ENABLE_EXH_ROOT_REDIRECT.enabled } returns DebugToggles.ENABLE_EXH_ROOT_REDIRECT.default
        mockkStatic(SOURCE_EXTENSIONS_FILE)
        every { any<Source>().getNameForMangaInfo(any()) } returns "source"
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
        resetVirtualDispatchers()
    }

    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `hiding under All covers every copy, and unhiding brings them all back`(type: ContentType) = runTest {
        when (type) {
            ContentType.MANGA -> onManga { hidesBoth(this@runTest, OWNER_COPY) }
            else -> onNovels { hidesBoth(this@runTest, null) }
        }
    }

    /** One source's hide says nothing about the copies the user can still see. */
    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `hiding under a source chip hides that copy alone, with no time`(type: ContentType) = runTest {
        val hidesOwn: suspend Page.(TestScope) -> Unit = { scope ->
            open(scope)
            page.selectSource(owner)
            scope.advanceUntilIdle()
            select(scope, listed().single())
            hide()
            scope.advanceUntilIdle()
            hidden.get() shouldBe setOf(copies.first())
        }
        when (type) {
            ContentType.MANGA -> onManga { hidesOwn(this@runTest) }
            else -> onNovels { hidesOwn(this@runTest) }
        }
    }

    /** An earlier change to the hidden set can hold a hide back, and the list may show another chip by then. */
    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `a hide reaches the copies of the list it was asked in, whatever chip is tapped next`(type: ContentType) =
        runTest {
            val switches: suspend Page.(TestScope) -> Unit = { scope ->
                open(scope)
                val earlier = CompletableDeferred<Unit>()
                val _ = scope.launchChangeHidden(hidden) { set -> set.also { earlier.await() } }
                select(scope, listed().single())
                hide()
                page.selectSource(owner)
                earlier.complete(Unit)
                scope.advanceUntilIdle()
                withClue("asked under All") {
                    hidden.get().filterNotTo(HashSet()) { it.startsWith("at:") } shouldBe copies
                    hidden.get().count { it.startsWith("at:") } shouldBe copies.size
                }

                hidden.set(emptySet())
                scope.advanceUntilIdle()
                val later = CompletableDeferred<Unit>()
                val _ = scope.launchChangeHidden(hidden) { set -> set.also { later.await() } }
                select(scope, listed().single())
                hide()
                page.selectSource(null)
                later.complete(Unit)
                scope.advanceUntilIdle()
                withClue("asked under a chip") { hidden.get() shouldBe setOf(copies.first()) }
            }
            when (type) {
                ContentType.MANGA -> onManga { switches(this@runTest) }
                else -> onNovels { switches(this@runTest) }
            }
        }

    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `a chapter the user saw stays listed where it joins one they hid`(type: ContentType) = runTest {
        // Whichever copy leads, one round hides that one.
        repeat(2) { hiddenCopy ->
            val stays: suspend Page.(TestScope) -> Unit = { scope ->
                hidden.set(
                    emptySet<String>().hiding(setOf(copies.toList()[hiddenCopy]), Instant.fromEpochMilliseconds(1)),
                )
                open(scope)
                withClue("copy $hiddenCopy hidden") { listed().size shouldBe 1 }
            }
            when (type) {
                ContentType.MANGA -> onManga { stays(this@runTest) }
                else -> onNovels { stays(this@runTest) }
            }
        }
    }

    /** A merged series' page with its All list, [copies] being its one chapter's keys, [owner]'s first. */
    private class Page(
        val page: EntryDetailsBehavior,
        val owner: Long,
        val hidden: Preference<Set<String>>,
        val copies: Set<String>,
        val hide: () -> Unit,
        val showHidden: () -> Unit,
        val unhide: () -> Unit,
    ) {
        suspend fun open(scope: TestScope) {
            page.state.first { it is EntryDetailsScreenState.Loaded && it.isMerged }
            scope.advanceUntilIdle()
        }

        fun listed() = (page.state.value as EntryDetailsScreenState.Loaded).chapters.items
            .filterIsInstance<EntryChapterListItem.Chapter>().map { it.id }

        fun select(scope: TestScope, row: Long) {
            page.toggleSelection(row, fromLongPress = false, shown = listOf(row))
            scope.advanceUntilIdle()
        }
    }

    private suspend fun TestScope.onManga(check: suspend Page.() -> Unit) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        val database = DatabaseBindings.providesDatabase(driver)
        driver.seedManga(OWNER, chapterId = OWNER_COPY, sourceId = OWNER)
        driver.seedManga(SIBLING, chapterId = SIBLING_COPY, sourceId = SIBLING)
        val prefs = EmittingPreferenceStore()
        val store = ViewModelStore()
        val model = mangaDetailsModel(
            OWNER,
            MangaRepositoryImpl(database),
            ChapterRepositoryImpl(database),
            longArrayOf(OWNER, SIBLING),
            stitch = listOf(ChapterUnit(OWNER_COPY, 0, 0), ChapterUnit(SIBLING_COPY, 0, 1)),
            prefs = prefs,
        ).also { store.put("manga", it) }
        try {
            Page(
                MangaEntryAdapter(
                    model,
                    mockk(relaxed = true),
                    noDuplicateMarking(),
                    noVolumePicking(),
                    noTagAliases(),
                ),
                OWNER,
                MangaPreferences(prefs).hiddenChapters(),
                setOf(
                    hiddenChapterKey(OWNER.toString(), "/$OWNER_COPY"),
                    hiddenChapterKey(SIBLING.toString(), "/$SIBLING_COPY"),
                ),
                model::hideSelected,
                model::toggleShowHidden,
                model::unhideSelected,
            ).check()
        } finally {
            // The model stops reading before the database closes.
            val job = model.viewModelScope.coroutineContext.job
            store.clear()
            job.join()
            driver.close()
        }
    }

    private suspend fun TestScope.onNovels(check: suspend Page.() -> Unit) =
        NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            val owner = harness.novel(harness.source("owner"))
            val sibling = harness.novel(harness.source("sibling"))
            val first = harness.chapter(owner, 1.0, name = "First")
            val copy = harness.chapter(sibling, 1.0, name = "First")
            harness.merge(owner, sibling)
            val model = harness.openDetails(owner)
            Page(
                NovelEntryAdapter(
                    model,
                    mockk(relaxed = true),
                    noDuplicateMarking(),
                    noVolumePicking(),
                    noTagAliases(),
                ),
                owner,
                harness.novelPreferences.hiddenChapters(),
                setOf(hiddenChapterKey("owner", first.url), hiddenChapterKey("sibling", copy.url)),
                model::hideSelected,
                model::toggleShowHidden,
                model::unhideSelected,
            ).check()
        }

    /** [row] is the listed row's id, null to take the one the stitch shows. */
    private suspend fun Page.hidesBoth(scope: TestScope, row: Long?) {
        open(scope)
        val target = row ?: listed().single()

        select(scope, target)
        hide()
        scope.advanceUntilIdle()
        withClue("hidden") {
            val (times, keys) = hidden.get().partition { it.startsWith("at:") }
            keys.toSet() shouldBe copies
            times.map { it.substringAfter('|') }.toSet() shouldBe copies
        }

        showHidden()
        scope.advanceUntilIdle()
        select(scope, target)
        unhide()
        scope.advanceUntilIdle()
        withClue("unhidden") { hidden.get() shouldBe emptySet() }
    }

    private companion object {
        const val OWNER = 1L
        const val SIBLING = 2L
        const val OWNER_COPY = 10L
        const val SIBLING_COPY = 20L
        const val DOWNLOADED_FILTER_FILE = "eu.kanade.domain.manga.model.MangaKt"
        const val SOURCE_EXTENSIONS_FILE = "eu.kanade.tachiyomi.source.SourceExtensionsKt"
    }
}
