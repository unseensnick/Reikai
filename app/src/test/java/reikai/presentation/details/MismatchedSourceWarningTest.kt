package reikai.presentation.details

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.manga.model.downloadedFilter
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.getNameForMangaInfo
import eu.kanade.tachiyomi.ui.manga.MangaViewModel
import eu.kanade.tachiyomi.ui.manga.mangaDetailsModel
import eu.kanade.tachiyomi.ui.manga.seedManga
import exh.debug.DebugToggles
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.domain.merge.ChapterUnit
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import tachiyomi.core.common.preference.TriState
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.manga.model.Manga

/** The page warns about a merged source numbering chapters in two ways, through the real model, until it is closed. */
class MismatchedSourceWarningTest {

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

    @Test
    fun `the warning shows until it is closed`() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        val database = DatabaseBindings.providesDatabase(driver)
        driver.seedManga(SPLIT, chapterId = 1L, sourceId = SPLIT)
        driver.seedManga(OTHER, chapterId = OTHER_COPY, sourceId = OTHER)
        // Chapters 1 to 20, each whole and in two parts; chapter 1's whole row is seeded above.
        val rows = (1..20).flatMap { listOf(it + 0.0, it + 0.1, it + 0.5) }.drop(1).withIndex()
            .joinToString { (index, number) ->
                "(${index + 2}, $SPLIT, '/split$number', '$number', 0, 0, 0, $number, ${index + 2}, 0, 0, '{}')"
            }
        driver.execute(
            null,
            "INSERT INTO chapter(id, manga_id, remote_url, remote_name, user_read, user_bookmark, " +
                "user_last_page_read, remote_chapter_number, remote_order, state_date_fetch, remote_date_upload, " +
                "remote_memo) VALUES $rows",
            0,
        ).await()
        val store = ViewModelStore()
        val model = mangaDetailsModel(
            OTHER,
            MangaRepositoryImpl(database),
            ChapterRepositoryImpl(database),
            longArrayOf(OTHER, SPLIT),
            stitch = listOf(ChapterUnit(1L, 0, 0), ChapterUnit(OTHER_COPY, 0, 1)),
        ).also { store.put("manga", it) }
        try {
            val page = pageOf(model)
            page.state.warned { it != null }.shouldNotBeNull()

            page.dismissMismatchedSource()
            page.state.warned { it == null } shouldBe null
        } finally {
            // The model stops reading before the database closes.
            val job = model.viewModelScope.coroutineContext.job
            store.clear()
            job.join()
            driver.close()
        }
    }

    private fun pageOf(model: MangaViewModel) =
        MangaEntryAdapter(model, mockk(relaxed = true), noDuplicateMarking(), noVolumePicking(), noTagAliases())

    /** The warned source's name on the first merged state it [satisfies]. */
    private suspend fun StateFlow<EntryDetailsScreenState>.warned(satisfies: (String?) -> Boolean): String? =
        filterIsInstance<EntryDetailsScreenState.Loaded>()
            .first { it.isMerged && satisfies(it.capabilities.mismatchedSourceName) }
            .capabilities.mismatchedSourceName

    private companion object {
        const val SPLIT = 1L
        const val OTHER = 2L
        const val OTHER_COPY = 100L
        const val DOWNLOADED_FILTER_FILE = "eu.kanade.domain.manga.model.MangaKt"
        const val SOURCE_EXTENSIONS_FILE = "eu.kanade.tachiyomi.source.SourceExtensionsKt"
    }
}
