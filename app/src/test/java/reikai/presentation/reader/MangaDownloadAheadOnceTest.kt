package reikai.presentation.reader

import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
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
        MangaReaderViewModelHarness.create().use { harness ->
            val manga = harness.manga(1L, source = 100L, title = "Series")
            (1..6).forEach { harness.chapter(10L + it, manga, it.toDouble()) }
            val asked = Collections.synchronizedList(mutableListOf<Long>())

            harness.open(
                manga,
                chapterId = 11L,
                preferences = mapOf("auto_download_while_reading" to 1),
                onDisk = setOf(11L, 12L, 13L),
                onDownload = { chapters -> asked += chapters.map { it.id } },
            ) { model, _ ->
                suspend fun readOn() {
                    val current: ReaderChapter = model.state.value.viewerChapters!!.currChapter
                    val pages = loadedPages(current, 8)
                    // Download-ahead only runs while the chapter being read is itself read from disk.
                    current.pageLoader = mockk<DownloadPageLoader>(relaxed = true)
                    pages.drop(3).dropLast(1).forEach { page -> harness.settle(model) { model.onPageSelected(page) } }
                }
                readOn()
                harness.settle(model) { val _ = model.loadNextChapter() }
                readOn()
            }

            asked shouldBe listOf(12L, 13L)
        }
    }
}
