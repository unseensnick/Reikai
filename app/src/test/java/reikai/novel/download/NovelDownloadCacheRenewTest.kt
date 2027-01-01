package reikai.novel.download

import com.hippo.unifile.UniFile
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import reikai.domain.download.DownloadIndexRules
import reikai.domain.download.DownloadReservations
import reikai.domain.download.openDownloadGuard
import reikai.domain.novel.isOnDevice
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.stubUniFileStatics
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.download.service.DownloadPreferences
import java.io.File
import kotlin.time.Instant

/**
 * A chapter written while the index scans the disk stays in the index, as Mihon's DownloadCache keeps it
 * by holding its lock across the whole scan. The write lands inside a rescan, between the novel folder's
 * listing and the swap: the listing runs what the write queued on the test's scheduler there and then, so
 * only the scan's lock can hold it back until the swap.
 */
class NovelDownloadCacheRenewTest {

    private val novel = Novel.create().copy(id = 1L, source = "src", title = "Novel")
    private val onDisk = chapter(10L, "old")
    private val written = chapter(11L, "new")

    private lateinit var cache: NovelDownloadCache

    /** Writes a chapter the next time a scan lists the novel folder, once armed. */
    private var duringScan: (() -> Unit)? = null

    private val novelDir = mockk<UniFile> {
        every { isDirectory } returns true
        every { name } returns "Novel"
        every { listFiles() } answers {
            duringScan?.also { duringScan = null }?.invoke()
            arrayOf(mockk<UniFile> { every { name } returns "old.html" })
        }
    }
    private val sourceDir = mockk<UniFile> {
        every { isFile } returns false
        every { name } returns "src"
        every { listFiles() } returns arrayOf(novelDir)
    }

    private fun root() = mockk<UniFile> {
        every { uri } returns mockk(relaxed = true)
        every { listFiles() } returns arrayOf(sourceDir)
    }

    private val provider = mockk<NovelDownloadProvider> {
        every { novelDirName(any<Novel>()) } returns "Novel"
        every { sourceFolderKey(any()) } returns "src"
        every { dropFolderMap() } just Runs
        every { novelDirName(any<String>()) } returns "Novel"
        every { chapterFileName(any<NovelChapter>()) } answers { "${firstArg<NovelChapter>().name}.html" }
        every { validChapterFileNames(any<String>(), any()) } answers { listOf("${firstArg<String>()}.html") }
        every { recoveredFiles(any()) } answers { firstArg<UniFile>().listFiles().orEmpty().toList() }
    }

    @TempDir
    lateinit var cacheDir: File

    @BeforeEach
    fun setUp() = stubUniFileStatics()

    @AfterEach
    fun tearDown() = unmockkAll()

    @Test
    fun `a cold export waits for file exclusions before taking its only snapshot`() = runTest {
        val exclusions = MutableSharedFlow<DownloadReservations>()
        val guard = openDownloadGuard()
        every { guard.reservations(any()) } returns exclusions
        val index = NovelDownloadCache(
            backgroundScope,
            mockk(relaxed = true) { every { cacheDir } returns this@NovelDownloadCacheRenewTest.cacheDir },
            mockk {
                every { changes } returns MutableSharedFlow()
                every { getNovelDownloadsDirectory() } returns
                    root()
            },
            provider,
            DownloadPreferences(InMemoryPreferenceStore()),
            guard,
        )
        val texts = NovelDownloadedTextsFixture.texts(listOf(onDisk), emptyMap(), cache = index)
        val snapshot = async { texts.chaptersOf(novel.id, sourceScoped = false).onDisk }
        runCurrent()
        snapshot.isCompleted shouldBe false
        exclusions.emit(DownloadReservations())
        snapshot.await().map { it.id } shouldBe listOf(onDisk.id)
    }

    @Test
    fun `a chapter written while the index scans stays downloaded`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        cache = NovelDownloadCache(
            fileGuard = openDownloadGuard(),
            scope = scope,
            context = mockk(relaxed = true) { every { cacheDir } returns this@NovelDownloadCacheRenewTest.cacheDir },
            storageManager = mockk {
                every { changes } returns MutableSharedFlow()
                every { getNovelDownloadsDirectory() } returns
                    root()
            },
            provider = provider,
            downloadPreferences = DownloadPreferences(InMemoryPreferenceStore()),
        )
        // The startup scan runs here, before the write is armed; the write rides the rescan.
        advanceUntilIdle()
        duringScan = {
            cache.addChapter(novel, written)
            runCurrent()
        }
        cache.invalidate()
        advanceUntilIdle()
        val indexed = cache.isOnDevice(novel, onDisk) to cache.isOnDevice(novel, written)
        scope.cancel()

        indexed shouldBe (true to true)
    }

    /** A Manual index is never checked against the folders again, so what it lost stayed lost until Reindex. */
    @Test
    fun `a download finished just before the app was killed is indexed at the next start`() = runTest {
        val manual = DownloadPreferences(EmittingPreferenceStore()).apply {
            downloadIndexRenewHours.set(DownloadIndexRules.MANUAL)
        }
        val files = mutableListOf("old.html")
        every { novelDir.listFiles() } answers
            { files.map { mockk<UniFile> { every { name } returns it } }.toTypedArray() }
        val first = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val killed = index(first, manual)
        advanceUntilIdle()
        files += "new.html"
        killed.addChapter(novel, written)
        runCurrent()
        first.cancel()

        val second = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val restarted = index(second, manual)
        advanceUntilIdle()
        val indexed = restarted.isOnDevice(novel, written)
        second.cancel()

        indexed shouldBe true
    }

    /** The card was out for one scan. That scan found nothing, and the next start believed it for hours. */
    @Test
    fun `downloads on a card that was out for a scan are indexed once it is back`() = runTest {
        var isIn = false
        val root = root()
        val preferences = DownloadPreferences(EmittingPreferenceStore())
        val first = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val out = index(first, preferences) { root.takeIf { isIn } }
        advanceUntilIdle()
        val whileOut = out.isOnDevice(novel, onDisk)
        first.cancel()
        isIn = true
        val saved = File(cacheDir, "novel_dl_index_v3.json")
        // A minute later
        saved.writeText(
            saved.readText().replace(Regex("\"lastRenew\":-(\\d+)")) {
                "\"lastRenew\":-${it.groupValues[1].toLong() - 61_000}"
            },
        )

        val second = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val back = index(second, preferences) { root }
        advanceUntilIdle()
        val onceBack = back.isOnDevice(novel, onDisk)
        second.cancel()

        listOf(whileOut, onceBack) shouldBe listOf(false, true)
    }

    private fun index(
        scope: CoroutineScope,
        preferences: DownloadPreferences,
        folder: () -> UniFile? = ::root,
    ) = NovelDownloadCache(
        fileGuard = openDownloadGuard(),
        scope = scope,
        context = mockk(relaxed = true) { every { cacheDir } returns this@NovelDownloadCacheRenewTest.cacheDir },
        storageManager = mockk {
            every { changes } returns MutableSharedFlow()
            every { getNovelDownloadsDirectory() } answers { folder() }
        },
        provider = provider,
        downloadPreferences = preferences,
    )

    private fun chapter(id: Long, name: String) = NovelChapter(
        id = id,
        novelId = 1L,
        url = "u$id",
        name = name,
        read = false,
        bookmark = false,
        lastTextProgress = 0L,
        chapterNumber = id.toDouble(),
        sourceOrder = id,
        dateFetch = Instant.fromEpochMilliseconds(0L),
        dateUpload = null,
        page = "",
    )
}
