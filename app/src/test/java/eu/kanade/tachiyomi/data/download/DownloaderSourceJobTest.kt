package eu.kanade.tachiyomi.data.download

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import nl.adaptivity.xmlutil.serialization.XML
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.download.ChapterSaved
import reikai.domain.download.DownloadProtection
import reikai.domain.download.downloadOwner
import reikai.domain.download.downloadRelease
import reikai.domain.manga.MangaPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.mockIoDispatcher
import reikai.util.resetIoDispatcher
import reikai.util.sourceContacts
import reikai.util.stubUniFileStatics
import reikai.util.testAppScope
import reikai.util.unstubUniFileStatics
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import java.io.IOException

/** How Mihon's downloader runs a source's chapters; only the source, the disk and the clock are faked. */
class DownloaderSourceJobTest {

    private val manga = Manga.create().copy(id = 1L, source = 1L, title = "Manga")
    private val first = chapter(10L)
    private val second = chapter(11L)

    private val guard = reikai.domain.download.openDownloadGuard()
    private val store = mockk<DownloadStore>(relaxed = true) { coEvery { restore() } returns emptyList() }
    private val fetched = mutableListOf<String>()
    private val saved = mutableListOf<Long>()
    private var fetching = 0
    private var mostFetchingAtOnce = 0

    // A fetch that ignores cancellation stands in for a page write, which blocks.
    private val blockingFetch = CompletableDeferred<Unit>()
    private var fetch: suspend (String) -> List<Page> = { url ->
        withContext(NonCancellable) { blockingFetch.await() }
        throw IOException("$url gone")
    }

    private val source = mockk<HttpSource> {
        every { id } returns manga.source
        coEvery { getPageList(any()) } coAnswers {
            val url = firstArg<SChapter>().url
            fetched += url
            mostFetchingAtOnce = maxOf(mostFetchingAtOnce, ++fetching)
            try {
                fetch(url)
            } finally {
                fetching--
            }
        }
        // A page image never finishes arriving.
        coEvery { getImage(any(), any()) } coAnswers { awaitCancellation() }
    }

    // With onDisk, every chapter is found already saved as an archive.
    private var onDisk = false
    private var folder = folderFake()

    @TempDir
    lateinit var root: File
    private val context = mockk<Context>(relaxed = true)
    private val mangaPreferences = MangaPreferences(EmittingPreferenceStore())

    // The downloader waits on its parallel-source setting, which an in-memory preference never emits.
    private val downloadPreferences = DownloadPreferences(EmittingPreferenceStore())

    @BeforeEach
    fun stubStatics() = stubUniFileStatics()

    @AfterEach
    fun tearDown() {
        unstubUniFileStatics()
        Dispatchers.resetMain()
        resetIoDispatcher()
    }

    @Test
    fun `a restarted downloader waits for the canceled one before fetching again`() = runTest {
        val downloader = downloader()
        val _ = downloader.queueChapters(manga, listOf(first), autoStart = false)
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()

        downloader.pause()
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()

        mostFetchingAtOnce shouldBe 1
        // Released here, since the test's app scope must end with its body and this fetch ignores the cancel.
        blockingFetch.complete(Unit)
    }

    @Test
    fun `a title folder removed during a page list fetch is recreated before the first page`() = runTest {
        val vanished = folderFake(manga.title)
        val current = folderFake(manga.title)
        val parent = folderFake("source")
        every { folder.findFile(any()) } returns parent
        every { parent.findFile(manga.title) } returns vanished
        every { vanished.createDirectory(any()) } returns null
        fetch = {
            every { parent.findFile(manga.title) } returns current
            listOf(Page(0, imageUrl = "$it/0"))
        }
        val downloader = downloader()
        val _ = downloader.queueChapters(manga, listOf(first), autoStart = false)
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()
        downloader.queueState.value.single().status shouldBe Download.State.DOWNLOADING
        downloader.pause()
    }

    @Test
    fun `a source's next chapter starts while the last pages of the current one download`() = runTest {
        fetch = { listOf(Page(0, imageUrl = "$it/0")) }
        val downloader = downloader()
        val _ = downloader.queueChapters(manga, listOf(first, second), autoStart = false)
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()

        fetched shouldContain second.url
    }

    @Test
    fun `with a delay set a source's next chapter waits for the current one to finish`() = runTest {
        fetch = { listOf(Page(0, imageUrl = "$it/0")) }
        mangaPreferences.downloadChapterDelayMs().set(3_000L)
        val downloader = downloader()
        val _ = downloader.queueChapters(manga, listOf(first, second), autoStart = false)
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()

        fetched shouldNotContain second.url
    }

    @Test
    fun `a failed chapter doubles the wait before the source's next one`() = runTest {
        fetch = { throw IOException("$it gone") }
        mangaPreferences.downloadChapterDelayMs().set(3_000L)
        val downloader = downloader()
        val _ = downloader.queueChapters(manga, listOf(first, second), autoStart = false)
        val _ = downloader.start()
        testScheduler.advanceTimeBy(5_999L)

        fetched shouldBe listOf(first.url)
    }

    @Test
    fun `after the wait the source's next chapter starts`() = runTest {
        fetch = { throw IOException("$it gone") }
        mangaPreferences.downloadChapterDelayMs().set(3_000L)
        val downloader = downloader()
        val _ = downloader.queueChapters(manga, listOf(first, second), autoStart = false)
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()

        fetched shouldBe listOf(first.url, second.url)
    }

    @Test
    fun `a page limit below one from a restored backup still downloads`() = runTest {
        downloadPreferences.parallelPageLimit.set(0)
        val downloader = downloader()
        val _ = downloader.queueChapters(manga, listOf(first), autoStart = false)
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()

        fetched shouldBe listOf(first.url)
        blockingFetch.complete(Unit)
    }

    @Test
    fun `a chapter it finds already saved is reported saved as it leaves the queue`() = runTest {
        onDisk = true
        val downloader = downloader()
        val _ = downloader.queueChapters(manga, listOf(first), autoStart = false)
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()

        (saved to downloader.queueState.value) shouldBe (listOf(first.id) to emptyList())
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `retrying a failed manga download follows only a verified link`(verified: Boolean) = runTest {
        val downloader = downloader()
        val _ = downloader.queueChapters(manga, listOf(first), autoStart = false)
        downloader.queueState.value.single().status = Download.State.ERROR
        val updated = first.copy(url = "/moved")
        val current = DownloadStore(
            context,
            mockk(),
            mockk(),
            mockk { coEvery { await(manga.id) } returns manga },
            mockk { coEvery { await(first.id) } returns updated },
        )
        coEvery { store.retitled(any()) } coAnswers { current.retitled(firstArg()) }
        coEvery { guard.inspect(any(), any(), listOf(first.downloadRelease())) } returns
            DownloadProtection(setOf(first.id), emptySet())
        coEvery { guard.verifiedMove(any(), any(), first.id, first.url, updated.url) } returns verified
        fetch = { awaitCancellation() }
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()
        fetched shouldBe if (verified) listOf(updated.url) else emptyList()
        downloader.pause()
    }

    @Test
    fun `a paused download rechecks the new chapter name before resuming`() = runTest {
        val downloader = downloader()
        val _ = downloader.queueChapters(manga, listOf(first), autoStart = false)
        val updated = first.copy(name = "Renamed")
        val current = DownloadStore(
            context,
            mockk(),
            mockk(),
            mockk { coEvery { await(manga.id) } returns manga },
            mockk {
                coEvery { await(first.id) } returns updated
            },
        )
        coEvery { store.retitled(any()) } coAnswers { current.retitled(firstArg()) }
        coEvery { guard.inspect(any(), any(), listOf(first.downloadRelease())) } returns
            DownloadProtection(setOf(first.id), emptySet())
        fetch = { awaitCancellation() }
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()

        downloader.queueState.value.single().chapter.name shouldBe updated.name
        fetched shouldBe listOf(updated.url)
        downloader.pause()
    }

    @Test
    fun `a chapter queued before its series was renamed downloads under the new title`() = runTest {
        val downloader = downloader()
        val _ = downloader.queueChapters(manga, listOf(first), autoStart = false)
        val renamed = manga.copy(title = "Renamed series")
        val current = DownloadStore(
            context,
            mockk(),
            mockk(),
            mockk { coEvery { await(manga.id) } returns renamed },
            mockk { coEvery { await(first.id) } returns first },
        )
        coEvery { store.retitled(any()) } coAnswers { current.retitled(firstArg()) }
        coEvery { guard.inspect(any(), manga.downloadOwner(), any()) } returns
            DownloadProtection(setOf(first.id), emptySet())
        fetch = { awaitCancellation() }
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()

        downloader.queueState.value.single().manga.title shouldBe renamed.title
        fetched shouldBe listOf(first.url)
        downloader.pause()
    }

    /** Keeping the page would leave an unfinished folder under a name the chapter no longer owns. */
    @Test
    fun `a chapter that goes unavailable while its page list loads leaves no folder`() = runTest {
        folder = UniFile.fromFile(root)!!
        var protection = DownloadProtection(emptySet(), emptySet())
        coEvery { guard.inspect(any(), any(), any()) } coAnswers { protection }
        fetch = {
            protection = DownloadProtection(stale = setOf(first.id), occupied = emptySet())
            listOf(Page(0, imageUrl = "$it/0"))
        }
        val downloader = downloader()
        val _ = downloader.queueChapters(manga, listOf(first), autoStart = false)
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()

        seriesFolder().list()!!.toList() shouldBe emptyList()
        downloader.queueState.value.single().status shouldBe Download.State.ERROR
    }

    /** The pages can take minutes, long enough for a refresh to give the chapter's name to another one. */
    @Test
    fun `a chapter that goes unavailable while its pages load is not saved`() = runTest {
        var protection = DownloadProtection(emptySet(), emptySet())
        coEvery { guard.inspect(any(), any(), any()) } coAnswers { protection }
        onePageOnDisk { protection = DownloadProtection(stale = setOf(first.id), occupied = emptySet()) }
        val downloader = downloader()
        val _ = downloader.queueChapters(manga, listOf(first), autoStart = false)
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()

        seriesFolder().list()!!.filterNot { it.endsWith(Downloader.TMP_DIR_SUFFIX) } shouldBe emptyList()
        saved shouldBe emptyList()
        downloader.queueState.value.single().status shouldBe Download.State.ERROR
    }

    /** The chapter's own name can still belong to a kept download of another chapter. */
    @Test
    fun `a chapter is saved under the name the file guard gives it`() = runTest {
        coEvery { guard.inspect(any(), any(), any()) } returns
            DownloadProtection(emptySet(), setOf(first.id), destinations = mapOf(first.id to "Given name"))
        onePageOnDisk()
        val downloader = downloader()
        val _ = downloader.queueChapters(manga, listOf(first), autoStart = false)
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()

        seriesFolder().list()!!.toList() shouldBe listOf("Given name")
        saved shouldBe listOf(first.id)
    }

    /**
     * Real folders under [root], and one page a source has already written when its address is asked for, with [then]
     * run at that moment. The .nomedia beside it keeps the finished folder from being scanned, which needs a device.
     */
    private fun onePageOnDisk(then: () -> Unit = {}) {
        folder = UniFile.fromFile(root)!!
        downloadPreferences.saveChaptersAsCBZ.set(false)
        fetch = { listOf(Page(0)) }
        every { source.name } returns "Source"
        every { source.getChapterUrl(any()) } returns "https://example.org/1"
        coEvery { source.getImageUrl(any()) } coAnswers {
            val unfinished = seriesFolder().listFiles()!!.single()
            File(unfinished, "001.jpg").writeText("page")
            File(unfinished, ".nomedia").writeText("")
            then()
            "https://example.org/1.jpg"
        }
    }

    private fun seriesFolder() = File(root.listFiles()!!.single(), manga.title)

    private fun TestScope.downloader(): Downloader {
        // The downloader restores its saved queue on Main as it is built and downloads on IO, both the test's clock.
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        mockIoDispatcher(StandardTestDispatcher(testScheduler))
        return Downloader(
            fileGuard = guard,
            scope = testAppScope(),
            context = context,
            provider = DownloadProvider(
                context,
                mockk<StorageManager> { every { getDownloadsDirectory() } returns folder },
                LibraryPreferences(InMemoryPreferenceStore()),
            ),
            cache = mockk(relaxed = true),
            sourceManager = mockk<SourceManager>().also { coEvery { it.get(manga.source) } returns source },
            chapterCache = mockk(relaxed = true) { coEvery { openImage(any()) } returns null },
            downloadPreferences = downloadPreferences,
            xml = XML.v1 {},
            getCategories = mockk { coEvery { await(any()) } returns emptyList() },
            getTracks = mockk { coEvery { await(any()) } returns emptyList() },
            store = store,
            notifier = mockk(relaxed = true),
            mangaPreferences = mangaPreferences,
            sourceContacts = testScheduler.sourceContacts(),
            chapterSaved = { ChapterSaved { _, chapterId, _ -> saved += chapterId } },
        )
    }

    private fun folderFake(name: String = "downloads"): UniFile = mockk(relaxed = true) {
        every { this@mockk.name } returns name
        every { isFile } returns false
        every { findFile(any()) } answers {
            if (onDisk && firstArg<String>().endsWith(".cbz")) mockk<UniFile>(relaxed = true) else null
        }
        every { listFiles() } returns emptyArray()
        every { createDirectory(any()) } answers { folderFake(firstArg()) }
    }

    // Mihon queues the highest source order first.
    private fun chapter(id: Long) =
        Chapter.create().copy(id = id, mangaId = manga.id, url = "u$id", name = "Ch $id", sourceOrder = -id)
}
