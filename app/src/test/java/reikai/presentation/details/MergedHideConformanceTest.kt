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

/**
 * Hiding a chapter in a merged series' All list hides every source's copy of it, so it stays hidden when another
 * source comes to lead, and unhiding it there brings every copy back. Through each type's real details model.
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
            ContentType.MANGA -> mangaHides()
            else -> {
                val _ = novelHides()
            }
        }
    }

    private suspend fun TestScope.mangaHides() {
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
            hidesBoth(
                MangaEntryAdapter(
                    model,
                    mockk(relaxed = true),
                    noDuplicateMarking(),
                    noVolumePicking(),
                    noTagAliases(),
                ),
                OWNER_COPY,
                MangaPreferences(prefs).hiddenChapters(),
                setOf(
                    hiddenChapterKey(OWNER.toString(), "/$OWNER_COPY"),
                    hiddenChapterKey(SIBLING.toString(), "/$SIBLING_COPY"),
                ),
                model::hideSelected,
                model::toggleShowHidden,
                model::unhideSelected,
            )
        } finally {
            // The model stops reading before the database closes.
            val job = model.viewModelScope.coroutineContext.job
            store.clear()
            job.join()
            driver.close()
        }
    }

    private suspend fun TestScope.novelHides() =
        NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            val owner = harness.novel(harness.source("owner"))
            val sibling = harness.novel(harness.source("sibling"))
            val first = harness.chapter(owner, 1.0, name = "First")
            val copy = harness.chapter(sibling, 1.0, name = "First")
            harness.merge(owner, sibling)
            val model = harness.openDetails(owner)
            hidesBoth(
                NovelEntryAdapter(
                    model,
                    mockk(relaxed = true),
                    noDuplicateMarking(),
                    noVolumePicking(),
                    noTagAliases(),
                ),
                null,
                harness.novelPreferences.hiddenChapters(),
                setOf(hiddenChapterKey("owner", first.url), hiddenChapterKey("sibling", copy.url)),
                model::hideSelected,
                model::toggleShowHidden,
                model::unhideSelected,
            )
        }

    /** [row] is the listed row's id, null to take the one the stitch shows. */
    private suspend fun TestScope.hidesBoth(
        page: EntryDetailsBehavior,
        row: Long?,
        hidden: Preference<Set<String>>,
        copies: Set<String>,
        hide: () -> Unit,
        showHidden: () -> Unit,
        unhide: () -> Unit,
    ) {
        page.state.first { it is EntryDetailsScreenState.Loaded && it.isMerged }
        advanceUntilIdle()
        val shown = (page.state.value as EntryDetailsScreenState.Loaded).chapters.items
            .filterIsInstance<EntryChapterListItem.Chapter>().single().id
        val target = row ?: shown

        page.toggleSelection(target, fromLongPress = false, shown = listOf(target))
        advanceUntilIdle()
        hide()
        advanceUntilIdle()
        withClue("hidden") { hidden.get() shouldBe copies }

        showHidden()
        advanceUntilIdle()
        page.toggleSelection(target, fromLongPress = false, shown = listOf(target))
        advanceUntilIdle()
        unhide()
        advanceUntilIdle()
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
