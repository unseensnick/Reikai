package reikai.presentation.reader

import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.novel.model.NovelChapter
import java.util.concurrent.ConcurrentHashMap

/**
 * Re-reading a series downloads ahead after the chapter being read, not from the earliest unread one.
 * Chapters 1 to 8, with 2, 3, 7 and 8 unread; chapter 5 is re-read, so its next chapter, 6, is read too.
 * With two chapters ahead the ones queued are 7 and 8, never 2 and 3.
 */
class RereadDownloadAheadConformanceTest {

    @BeforeEach
    fun setUp() = Dispatchers.setMain(StandardTestDispatcher())

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `re-reading a chapter downloads ahead from the chapters after it`(probe: RereadAheadProbe) = runTest {
        probe.queuedAhead(this) shouldBe setOf(7.0, 8.0)
    }

    companion object {
        @JvmStatic
        fun probes() = listOf(MangaRereadAhead(), NovelRereadAhead())
    }
}

private val UNREAD = setOf(2.0, 3.0, 7.0, 8.0)

interface RereadAheadProbe {

    /** The chapter numbers download-ahead queues while chapter 5 is re-read. */
    suspend fun queuedAhead(scope: TestScope): Set<Double>
}

class MangaRereadAhead : RereadAheadProbe {

    override fun toString() = "manga"

    override suspend fun queuedAhead(scope: TestScope) = MangaReaderViewModelHarness.create().use { harness ->
        val manga = harness.manga(1L, 100L, "Manga")
        (1..8).forEach { harness.chapter(10L + it, manga, it.toDouble(), read = it.toDouble() !in UNREAD) }
        val queued = ConcurrentHashMap.newKeySet<Double>()
        harness.open(
            manga,
            chapterId = 15L,
            preferences = mapOf("auto_download_while_reading" to 2),
            onDisk = setOf(15L, 16L),
            onDownload = { downloaded -> downloaded.forEach { queued += it.chapterNumber } },
        ) { model, state ->
            val current = state.viewerChapters!!.currChapter
            // Download-ahead only runs while the chapter being read is itself read from disk.
            current.pageLoader = mockk<DownloadPageLoader>(relaxed = true)
            model.onPageSelected(loadedPages(current, 2)[1])
            // Queued off the virtual clock, in one call
            withContext(Dispatchers.Default) {
                withTimeoutOrNull(5_000) { while (queued.isEmpty()) delay(20) }
                delay(100)
            }
            queued
        }
    }
}

class NovelRereadAhead : RereadAheadProbe {

    override fun toString() = "novel"

    override suspend fun queuedAhead(scope: TestScope): Set<Double> =
        NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
            val novel = harness.novel(harness.source("src"))
            val chapters = (1..8).associate {
                it.toDouble() to harness.chapter(novel, it.toDouble(), read = it.toDouble() !in UNREAD)
            }
            val numberOf = chapters.entries.associate { (number, seeded) -> seeded.id to number }
            val queued = ConcurrentHashMap.newKeySet<Double>()
            coEvery { harness.downloadManager.downloadChapters(any()) } answers {
                firstArg<List<NovelChapter>>().forEach { queued += numberOf.getValue(it.id) }
            }
            harness.novelPreferences.autoDownloadWhileReading().set(2)
            harness.open(novel, chapters.getValue(5.0).id)
            scope.advanceUntilIdle()
            queued
        }
}
