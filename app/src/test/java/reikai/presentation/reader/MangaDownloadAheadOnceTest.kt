package reikai.presentation.reader

import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import java.util.Collections

/** Download ahead reads every chapter of the group, and the manga reader asks for it on every page. */
class MangaDownloadAheadOnceTest {

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    @Test
    fun `the chapters ahead are queued once per chapter read, however many pages it has`() = runTest {
        askedFor { readOn ->
            readOn()
            harness.settle(model) { val _ = model.loadNextChapter() }
            readOn()
        } shouldBe listOf(12L, 13L)
    }

    /** Asking again is what puts a failed download back in line. */
    @Test
    fun `a chapter ahead whose download failed is asked for again on the next page`() = runTest {
        val failed = mutableSetOf<Long>()
        askedFor(failed) { readOn ->
            readOn()
            failed += 12L
            harness.settle(model) { model.onPageSelected(pages.last()) }
        } shouldBe listOf(12L, 12L)
    }

    private class Reading(val harness: MangaReaderViewModelHarness, val model: ReaderViewModel) {
        lateinit var pages: List<ReaderPage>
    }

    /** The chapters asked for over [read], given a step that turns the pages of the open chapter but its last. */
    private suspend fun askedFor(
        failed: Set<Long> = emptySet(),
        read: suspend Reading.(readOn: suspend () -> Unit) -> Unit,
    ): List<Long> = MangaReaderViewModelHarness.create().use { harness ->
        val manga = harness.manga(1L, source = 100L, title = "Series")
        (1..6).forEach { harness.chapter(10L + it, manga, it.toDouble()) }
        val asked = Collections.synchronizedList(mutableListOf<Long>())
        harness.open(
            manga,
            chapterId = 11L,
            preferences = mapOf("auto_download_while_reading" to 1),
            onDisk = setOf(11L, 12L, 13L),
            onDownload = { chapters -> asked += chapters.map { it.id } },
            failedDownloads = failed,
        ) { model, _ ->
            val reading = Reading(harness, model)
            reading.read {
                val current: ReaderChapter = model.state.value.viewerChapters!!.currChapter
                reading.pages = loadedPages(current, 8)
                // Download-ahead only runs while the chapter being read is itself read from disk.
                current.pageLoader = mockk<DownloadPageLoader>(relaxed = true)
                reading.pages.drop(3).dropLast(1).forEach { page ->
                    harness.settle(model) { model.onPageSelected(page) }
                }
            }
        }
        asked
    }
}
