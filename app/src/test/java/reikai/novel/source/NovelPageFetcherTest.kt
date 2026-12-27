package reikai.novel.source

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.novel.NovelChapterSyncRules
import reikai.data.novel.NovelRepositoryImpl
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.NoChapterNumberOverrides
import reikai.domain.chapter.NoChapterTombstones
import reikai.domain.chapter.noHiddenCarry
import reikai.domain.entry.EntryId
import reikai.domain.merge.testNewChapterDownloads
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelUpdate
import reikai.novel.download.NovelChapterSaver.SaveResult
import reikai.novel.download.NovelDownloadManager
import reikai.novel.host.ChapterItem
import reikai.novel.host.SourceNovel
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.domain.library.service.LibraryPreferences
import kotlin.time.Instant

class NovelPageFetcherTest {

    private val novel = Novel.create().copy(id = 1L, source = "src", url = "/1", title = "N", totalPages = 2L)
    private val written = mutableListOf<NovelUpdate>()

    private suspend fun useDetailsPage(storedChapters: List<NovelChapter>) {
        val fetch = mockk<NovelPageFetch> {
            coEvery { details(any(), any(), any()) } returns SourceNovel(path = "/1", name = "N", totalPages = 4)
        }
        val source = mockk<NovelSource> {
            every { id } returns "src"
            every { pageFetch } returns fetch
        }
        val _ = NovelPageFetcher(
            novelRepo = mockk<NovelRepository> {
                coEvery { getById(1L) } returns novel
                coEvery { update(any<NovelUpdate>()) } answers {
                    written += firstArg<NovelUpdate>()
                    true
                }
            },
            chapterRepo = mockk<NovelChapterRepository> { coEvery { getByNovelId(1L) } returns storedChapters },
            sourceManager = mockk<NovelSourceManager>().also { coEvery { it.get("src") } returns source },
            libraryPreferences = LibraryPreferences(InMemoryPreferenceStore()),
            syncRules = NovelChapterSyncRules(
                mockk(),
                InMemoryChapterCopyMarks(),
                NoChapterTombstones,
                noHiddenCarry(),
            ),
            coverCache = mockk(relaxed = true),
            saver = mockk(),
            novelDownloadManager = { mockk(relaxed = true) },
            filterChaptersForDownload = mockk(),
            newChapterDownloads = testNewChapterDownloads(),
            savedAsDownload = { _, _, _ -> },
        ).useForDetails(1L, "https://src.example/1", "<html/>")
    }

    /** The update walks on from the stored count, so raising it here would skip the pages between. */
    @Test
    fun `a details page leaves the page count of a novel with chapters`() = runTest {
        useDetailsPage(listOf(mockk()))

        written.single().totalPages shouldBe 2L
    }

    /** Nothing is stored to walk from, and the details screen builds its page selector from the count. */
    @Test
    fun `a details page gives a novel with no chapters its page count`() = runTest {
        useDetailsPage(emptyList())

        written.single().totalPages shouldBe 4L
    }

    /** A refresh queues these too, so a chapter list loaded from a page must not leave them out. */
    @Test
    fun `a chapter list page queues the new chapters the download setting takes`() = runTest {
        queuedFromPage { true } shouldBe listOf("/1/1")
    }

    @Test
    fun `a chapter list page leaves out a chapter another source of the series holds`() = runTest {
        queuedFromPage { false } shouldBe emptyList()
    }

    private suspend fun queuedFromPage(wants: (Long) -> Boolean): List<String> {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        val database = DatabaseBindings.providesDatabase(driver)
        val novels = NovelRepositoryImpl(database)
        val stored = novels.getById(novels.insert(novel.copy(id = -1L))!!)!!
        val fetch = mockk<NovelPageFetch> {
            coEvery { chapters(any(), any(), any()) } returns listOf(ChapterItem(name = "Chapter 1", path = "/1/1"))
        }
        val queued = mutableListOf<String>()
        val downloads = mockk<NovelDownloadManager>(relaxed = true) {
            coEvery { downloadChapters(any()) } answers { queued += firstArg<List<NovelChapter>>().map { it.url } }
        }

        val _ = pageFetcher(novels, NovelChapterRepositoryImpl(database), fetch, downloads, wants)
            .useForChapters(stored.id, "https://src.example/1", "<html/>")
        driver.close()
        return queued
    }

    private fun pageFetcher(
        novels: NovelRepository,
        chapters: NovelChapterRepository,
        fetch: NovelPageFetch,
        downloads: NovelDownloadManager,
        wants: (Long) -> Boolean,
    ) = NovelPageFetcher(
        novelRepo = novels,
        chapterRepo = chapters,
        sourceManager = mockk<NovelSourceManager>().also {
            coEvery { it.get("src") } returns mockk { every { pageFetch } returns fetch }
        },
        libraryPreferences = LibraryPreferences(InMemoryPreferenceStore()),
        syncRules = NovelChapterSyncRules(
            NoChapterNumberOverrides,
            InMemoryChapterCopyMarks(),
            NoChapterTombstones,
            noHiddenCarry(),
        ),
        coverCache = mockk(relaxed = true),
        saver = mockk(),
        novelDownloadManager = { downloads },
        filterChaptersForDownload = mockk { coEvery { await(any(), any()) } answers { secondArg() } },
        newChapterDownloads = testNewChapterDownloads(wants),
        savedAsDownload = { _, _, _ -> },
    )

    private val chapter = NovelChapter(
        id = 7L, novelId = 1L, url = "/1/7", name = "Chapter 7", read = false, bookmark = false,
        lastTextProgress = 0L, chapterNumber = 7.0, sourceOrder = 0L,
        dateFetch = Instant.fromEpochMilliseconds(0L), dateUpload = null, page = "",
    )

    private val savedAsDownload = mutableListOf<Triple<EntryId, Long, Long>>()

    private fun textFetcher(text: suspend () -> String, saved: SaveResult = SaveResult.SAVED): NovelPageFetcher {
        val fetch = mockk<NovelPageFetch> { coEvery { chapterText(any(), any(), any()) } coAnswers { text() } }
        val source = mockk<NovelSource> { every { pageFetch } returns fetch }
        return NovelPageFetcher(
            novelRepo = mockk<NovelRepository> { coEvery { getById(1L) } returns novel },
            chapterRepo = mockk<NovelChapterRepository> {
                coEvery { getById(any()) } answers { chapter.copy(id = firstArg()) }
                coEvery { getByNovelId(1L) } returns emptyList()
            },
            sourceManager = mockk<NovelSourceManager>().also { coEvery { it.get("src") } returns source },
            libraryPreferences = LibraryPreferences(InMemoryPreferenceStore()),
            syncRules = NovelChapterSyncRules(
                mockk(),
                InMemoryChapterCopyMarks(),
                NoChapterTombstones,
                noHiddenCarry(),
            ),
            coverCache = mockk(relaxed = true),
            saver = mockk { coEvery { save(any(), any(), any(), any()) } returns saved },
            novelDownloadManager = { mockk(relaxed = true) },
            filterChaptersForDownload = mockk(),
            newChapterDownloads = testNewChapterDownloads(),
            savedAsDownload = { series, chapterId, order -> savedAsDownload += Triple(series, chapterId, order) },
        )
    }

    // What follows a download, such as translating it ahead, follows a page saved as one
    @ParameterizedTest(name = "{0}")
    @CsvSource("SAVED, 1", "NAME_TAKEN, 0", "FAILED, 0")
    fun `a page saved as a chapter's download is told of as one`(result: SaveResult, told: Int) = runTest {
        val _ = textFetcher({ "<p>Text</p>" }, result).useForChapterText(7L, "https://src.example/1/7", "<html/>")

        savedAsDownload shouldBe List(told) { Triple(EntryId.Novel(1L), 7L, 0L) }
    }

    /** The reader reloads an open chapter, or retries a failed one, on this. */
    @Test
    fun `a saved chapter's text is announced to the reader`() = runTest {
        val fetcher = textFetcher({ "<p>Text</p>" })
        val announced = async(start = CoroutineStart.UNDISPATCHED) { fetcher.chapterSaved.first() }

        val _ = fetcher.useForChapterText(7L, "https://src.example/1/7", "<html/>")

        announced.await() shouldBe 7L
    }

    // The reader is busy reloading the first while the rest land, as when pages are saved in quick turns
    @Test
    fun `every chapter a burst of saves replaced is announced, however far behind the reader is`() = runTest {
        val fetcher = textFetcher({ "<p>Text</p>" })
        val busy = CompletableDeferred<Unit>()
        val announced = mutableListOf<Long>()
        val reader = launch(start = CoroutineStart.UNDISPATCHED) {
            fetcher.chapterSaved.collect {
                announced += it
                busy.await()
            }
        }

        (1L..20L).forEach { val _ = fetcher.useForChapterText(it, "https://src.example/1/$it", "<html/>") }
        busy.complete(Unit)
        advanceUntilIdle()

        announced.toSet() shouldBe (1L..20L).toSet()
        reader.cancel()
    }

    @Test
    fun `a page with no chapter text says so`() = runTest {
        textFetcher({ " " }).useForChapterText(7L, "https://src.example/1/7", "<html/>") shouldBe
            NovelPageFetcher.ChapterFromPage.NO_TEXT
    }

    @Test
    fun `a chapter whose file name another chapter holds says so`() = runTest {
        textFetcher({ "<p>Text</p>" }, SaveResult.NAME_TAKEN).useForChapterText(7L, "u", "<html/>") shouldBe
            NovelPageFetcher.ChapterFromPage.NAME_TAKEN
    }

    @Test
    fun `a source parser that throws on the page is reported, not thrown`() = runTest {
        textFetcher({ throw IllegalStateException("parser") }).useForChapterText(7L, "u", "<html/>") shouldBe
            NovelPageFetcher.ChapterFromPage.UNREADABLE
    }

    /** A site may spread its list over several pages, so a chapter one page leaves out is still the novel's. */
    @ParameterizedTest(name = "{0} then page {1}")
    @CsvSource(
        "1 2 3, 3 4, 1 2 3 4",
        "1 2 5 6, 3 4, 1 2 3 4 5 6",
        "3 4, 2 3, 2 3 4",
        "1 2 4, 2 3, 1 2 3 4",
        "1 2, 3 4, 1 2 3 4",
        "3 1, 2 1, 3 2 1",
    )
    fun `a chapter list page keeps the stored chapters it does not list and goes beside them`(
        stored: String,
        page: String,
        expected: String,
    ) = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        val database = DatabaseBindings.providesDatabase(driver)
        val novels = NovelRepositoryImpl(database)
        val chapters = NovelChapterRepositoryImpl(database)
        val series = novels.getById(novels.insert(novel.copy(id = -1L))!!)!!
        stored.split(' ').forEachIndexed { index, number ->
            val _ = chapters.insert(
                chapter.copy(
                    id = -1L,
                    novelId = series.id,
                    url = "/1/$number",
                    name = "Chapter $number",
                    read = true,
                    chapterNumber = number.toDouble(),
                    sourceOrder = index.toLong(),
                ),
            )
        }
        val fetch = mockk<NovelPageFetch> {
            coEvery { chapters(any(), any(), any()) } returns
                page.split(' ').map { ChapterItem(name = "Chapter $it", path = "/1/$it") }
        }

        val _ = pageFetcher(novels, chapters, fetch, mockk(relaxed = true)) { false }
            .useForChapters(series.id, "https://src.example/1", "<html/>")

        val kept = chapters.getByNovelId(series.id).sortedBy { it.sourceOrder }
        driver.close()
        kept.joinToString(" ") { it.url.removePrefix("/1/") } shouldBe expected
        kept.filter { it.read }.map { it.url } shouldBe stored.split(' ').map { "/1/$it" }
    }
}
