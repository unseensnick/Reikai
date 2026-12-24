package reikai.presentation.reader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import java.io.IOException

/** What the manga reader stores for a page turn it held back, once the hold is written. */
class MangaProgressSaveTest {

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    @Test
    fun `a page that fails after it is turned to does not displace the good page held before it`() = runTest {
        storedAfter { model, pages ->
            model.onPageSelected(pages[5])
            pages[6].status = Page.State.DownloadImage
            model.onPageSelected(pages[6])
            pages[6].status = Page.State.Error(IOException("no connection"))
        } shouldBe 5L
    }

    @Test
    fun `a run of pages that all fail leaves the last good page`() = runTest {
        storedAfter { model, pages ->
            model.onPageSelected(pages[5])
            model.onPageSelected(pages[6])
            model.onPageSelected(pages[7])
            pages[6].status = Page.State.Error(IOException("no connection"))
            pages[7].status = Page.State.Error(IOException("no connection"))
        } shouldBe 5L
    }

    @Test
    fun `a page still loading when the hold is written is stored`() = runTest {
        storedAfter { model, pages ->
            model.onPageSelected(pages[5])
            pages[6].status = Page.State.DownloadImage
            model.onPageSelected(pages[6])
        } shouldBe 6L
    }

    /** The page stored for a ten page chapter once [turn] has run and the hold is written. */
    private suspend fun storedAfter(turn: (ReaderViewModel, List<ReaderPage>) -> Unit): Long =
        MangaReaderViewModelHarness.create().use { harness ->
            val manga = harness.manga(1L, source = 100L, title = "Series")
            harness.chapter(10L, manga, 1.0)
            harness.open(manga, chapterId = 10L) { model, state ->
                val pages = loadedPages(state.viewerChapters!!.currChapter, 10)
                harness.settle(model) {
                    turn(model, pages)
                    model.flushProgress()
                }
                harness.stored(10L).lastPageRead.toLong()
            }
        }

    @Test
    fun `a page that failed to load does not displace the good page held before it`() = runTest {
        MangaReaderViewModelHarness.create().use { harness ->
            val manga = harness.manga(1L, source = 100L, title = "Series")
            harness.chapter(10L, manga, 1.0)
            harness.open(manga, chapterId = 10L) { model, state ->
                val pages = loadedPages(state.viewerChapters!!.currChapter, 10)
                harness.settle(model) {
                    model.onPageSelected(pages[5])
                    pages[6].status = Page.State.Error(IOException("no connection"))
                    model.onPageSelected(pages[6])
                    model.flushProgress()
                }
                harness.stored(10L).lastPageRead.toLong()
            } shouldBe 5L
        }
    }
}
