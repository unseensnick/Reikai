package reikai.novel.download

import android.app.NotificationManager
import android.content.Context
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.util.system.NetworkState
import eu.kanade.tachiyomi.util.system.activeNetworkState
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.domain.download.DownloadProtection
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.source.ReikaiSourcePreferences
import reikai.novel.source.EmptyChapterException
import reikai.novel.source.NovelSource
import reikai.novel.source.NovelSourceManager
import reikai.util.byIdsFromById
import reikai.util.mockIoDispatcher
import reikai.util.resetIoDispatcher
import reikai.util.sourceContacts
import reikai.util.testAppScope
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.i18n.MR
import kotlin.time.Instant

/** A nearly full device refuses a novel chapter before fetching it, as Mihon's Downloader refuses a manga one. */
class NovelDownloadManagerStorageTest {

    private val novel = Novel.create().copy(id = 1L, source = "src", title = "Novel")
    private val chapter = NovelChapter(
        id = 10L,
        novelId = 1L,
        url = "u10",
        name = "Ch 10",
        read = false,
        bookmark = false,
        lastTextProgress = 0L,
        chapterNumber = 10.0,
        sourceOrder = 10L,
        dateFetch = Instant.fromEpochMilliseconds(0L),
        dateUpload = null,
        page = "",
    )

    private val context = mockk<Context>(relaxed = true) {
        every { getSharedPreferences(any(), any()) } returns FakeSharedPreferences()
        every { getSystemService(NotificationManager::class.java) } returns mockk<NotificationManager>(relaxed = true)
    }
    private var fetches = 0
    private val source = mockk<NovelSource> {
        every { minimumRequestDelayMs } returns 0L
        coEvery { parseChapter(any()) } answers {
            fetches++
            "text"
        }
    }
    private val sourceManager = mockk<NovelSourceManager>().also { coEvery { it.get("src") } returns source }

    // The drain runs on IO and retries with a real backoff, so IO is put on the scheduler runTest drives.
    private val scheduler = TestCoroutineScheduler()

    private val provider = mockk<NovelDownloadProvider> { every { availableSpace() } returns 1024L }

    private val guard = reikai.domain.download.openDownloadGuard()
    private val manager = NovelDownloadManager(
        fileGuard = guard,
        scope = testAppScope(StandardTestDispatcher(scheduler)),
        context = context,
        provider = provider,
        cache = mockk { coEvery { indexedChapterIds(novel, any()) } returns emptySet() },
        chapterRepo = mockk<NovelChapterRepository> { coEvery { getById(10L) } returns chapter },
        novelRepo = mockk<NovelRepository> {
            byIdsFromById()
            coEvery { getById(1L) } returns novel
        },
        sourceManager = sourceManager,
        installer = mockk { coEvery { ensureLoaded() } just runs },
        downloadPreferences = DownloadPreferences(InMemoryPreferenceStore()),
        sourcePreferences = ReikaiSourcePreferences(InMemoryPreferenceStore()),
        novelPreferences = NovelPreferences(InMemoryPreferenceStore()),
        saver = mockk {
            coEvery { prepare(any(), any(), any()) } answers { secondArg() }
            coEvery { write(any(), any(), any()) } returns NovelChapterSaver.SaveResult.SAVED
        },
        securityPreferences = SecurityPreferences(InMemoryPreferenceStore()),
        adultChecker = mockk { coEvery { adultNovelIdsAmong(any()) } returns emptySet() },
        sourceTitles = mockk(),
        getEntryCustomInfo = mockk { coEvery { await(any()) } returns null },
        sourceContacts = scheduler.sourceContacts(),
        chapterSaved = { _, _, _ -> },
    )

    @Test
    fun `a book checks ownership once per revision and refuses a newly reserved file`() = runTest(scheduler) {
        val next = chapter.copy(id = 11, url = "u11", name = "Ch 11")
        every { provider.readChapter(novel, chapter) } returns "first"
        every { provider.readChapter(novel, next) } returns "second"
        every { guard.novelVersion() } returns 1L
        val read = manager.bookReader(novel, listOf(chapter, next))
        read(chapter) shouldBe "first"
        read(next) shouldBe "second"
        coVerify(exactly = 1) { guard.inspect(any(), any(), any()) }

        every { guard.novelVersion() } returns 2L
        coEvery { guard.inspect(any(), any(), any()) } returns DownloadProtection(emptySet(), setOf(next.id))
        read(next) shouldBe null
    }

    @Test
    fun `a renamed novel chapter opens the live row while the old reader is open`() = runTest(scheduler) {
        val cached = chapter.copy(name = "Previous")
        coEvery { guard.inspect(any(), any(), any()) } returnsMany listOf(
            DownloadProtection(setOf(chapter.id), emptySet()),
            DownloadProtection(emptySet(), emptySet()),
        )
        every { provider.readChapter(novel, chapter) } returns "fresh"

        manager.getChapterText(novel, cached) shouldBe "fresh"
    }

    // As an exported book would otherwise hold a blank chapter, and the reader show a blank page
    @Test
    fun `a downloaded chapter whose file was emptied fails to read`() = runTest(scheduler) {
        every { provider.readChapter(novel, chapter) } returns "\n"

        shouldThrow<EmptyChapterException> { manager.getChapterText(novel, chapter) }.reason shouldBe
            MR.strings.novel_download_empty
    }

    @BeforeEach
    fun setUp() {
        mockIoDispatcher(StandardTestDispatcher(scheduler))
        mockkObject(NovelDownloadWorker.Companion)
        every { NovelDownloadWorker.start(any(), any()) } just runs
        mockkStatic(Context::activeNetworkState)
        every { any<Context>().activeNetworkState() } returns NetworkState(true, true, true)
    }

    @AfterEach
    fun tearDown() {
        resetIoDispatcher()
        unmockkObject(NovelDownloadWorker.Companion)
        unmockkStatic(Context::activeNetworkState)
    }

    @Test
    fun `a chapter is refused unfetched when the device is nearly full`() = runTest(scheduler) {
        manager.downloadChapters(listOf(chapter))

        manager.runQueue(onProgress = {}, onError = { _, _, _, _ -> })

        manager.queueState.value.map { it.state } shouldBe listOf(NovelDownload.State.ERROR)
        fetches shouldBe 0
    }
}
