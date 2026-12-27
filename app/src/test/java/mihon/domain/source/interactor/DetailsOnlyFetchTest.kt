package mihon.domain.source.interactor

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.chapter.interactor.SyncChaptersWithSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.data.chapter.ChapterNumberOverrideRepositoryImpl
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.NoChapterTombstones
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.chapter.noHiddenCarry
import reikai.domain.library.StoredType
import reikai.domain.local.LocalSeriesLocks
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.chapter.interactor.ShouldUpdateDbChapter
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga

/**
 * A fetch of details alone or chapters alone, over the real chapter sync and database. A source hands back the
 * chapters it was given when none were asked for, and those are the stored rows, not what the source says.
 */
class DetailsOnlyFetchTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database
    private val manga = Manga.create().copy(id = OWNER, title = "T", source = 1)

    @BeforeEach
    fun setUp() = runTest {
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        database = DatabaseBindings.providesDatabase(driver)
        driver.execute(
            null,
            "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, state_initialized, " +
                "user_reader_flags, user_chapter_flags, state_cover_last_modified, user_favorite_at, " +
                "remote_update_strategy, state_chapter_fetch_interval, user_notes, remote_memo) VALUES " +
                "($OWNER, 1, 'u', 'T', 0, 0, 0, 0, 0, 0, 0, 0, '', '{}')",
            0,
        ).await()
        val _ = fetch(details = false)
    }

    @AfterEach
    fun tearDown() = driver.close()

    @Test
    fun `keeps the source's own number under a corrected one`() = runTest {
        val overrides = ChapterNumberOverrideRepositoryImpl(database)
        overrides.set(StoredType.MANGA, OWNER, URL, 6.0)

        val _ = fetch(details = true)
        overrides.clear(StoredType.MANGA, OWNER, URL)

        ChapterRepositoryImpl(database).getChapterByMangaId(OWNER).single { it.url == URL }.chapterNumber shouldBe 5.0
    }

    @Test
    fun `succeeds when the source answers with no chapters`() = runTest {
        fetch(details = true, answer = { emptyList() }).isSuccess shouldBe true
    }

    // The details page fetches a manga's details only while its row is not marked as having them.

    @Test
    fun `a fetch of chapters alone leaves the details to be fetched later`() = runTest {
        hasDetails() shouldBe false
    }

    @Test
    fun `a fetch of details marks the manga as having them`() = runTest {
        val _ = fetch(details = true)

        hasDetails() shouldBe true
    }

    /** The row handed to a chapters-only fetch may have been read before another fetch saved the details. */
    @Test
    fun `a fetch of chapters alone over a row read earlier keeps the details marked as fetched`() = runTest {
        val _ = fetch(details = true)

        val _ = fetch(details = false)

        hasDetails() shouldBe true
    }

    private suspend fun hasDetails() = MangaRepositoryImpl(database).getMangaById(OWNER).initialized

    private suspend fun fetch(
        details: Boolean,
        answer: (List<SChapter>) -> List<SChapter> = { stored ->
            if (details) stored else listOf(chapter())
        },
    ) = UpdateMangaFromRemote(
        sourceManager = mockk(relaxed = true),
        chapterRepository = ChapterRepositoryImpl(database),
        mangaRepository = MangaRepositoryImpl(database),
        syncChaptersWithSource = SyncChaptersWithSource(
            downloadManager = mockk(relaxed = true),
            downloadProvider = mockk(relaxed = true),
            chapterRepository = ChapterRepositoryImpl(database),
            shouldUpdateDbChapter = ShouldUpdateDbChapter(),
            updateManga = mockk(relaxed = true),
            getExcludedScanlators = mockk(relaxed = true),
            libraryPreferences = LibraryPreferences(InMemoryPreferenceStore()),
            chapterNumberOverrides = ChapterNumberOverrideRepositoryImpl(database),
            chapterCopyMarks = InMemoryChapterCopyMarks(),
            localTombstones = NoChapterTombstones,
            hiddenCarry = noHiddenCarry(),
        ),
        coverCache = mockk(relaxed = true),
        libraryPreferences = LibraryPreferences(InMemoryPreferenceStore()),
        downloadManager = mockk(relaxed = true),
        seriesLocks = LocalSeriesLocks(NoLocalVolumes).apply { open() },
    )(
        source = mockk<Source> {
            every { id } returns 1L
            coEvery { getMangaUpdate(any(), any(), any(), any()) } answers {
                SMangaUpdate(firstArg(), answer(secondArg()))
            }
        },
        manga = manga,
        fetchDetails = details,
        fetchChapters = !details,
    )

    private fun chapter() = SChapter.create().apply {
        url = URL
        name = "Chapter 5"
        chapter_number = 5f
        date_upload = 1000L
    }

    private companion object {
        const val OWNER = 1L
        const val URL = "/c5"
    }
}
