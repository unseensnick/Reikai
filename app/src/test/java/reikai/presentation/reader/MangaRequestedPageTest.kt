package reikai.presentation.reader

import eu.kanade.domain.manga.model.readerOrientation
import eu.kanade.domain.manga.model.readingMode
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers

/**
 * The page a manga chapter reopens at when its viewer is built again, which the three image viewers
 * read straight off `requestedPage`. A finished chapter opens at its start when it is picked or stepped
 * to, but paging back into it must keep the page on screen, or a rotation drops the reader on page 1.
 * Manga only: a novel's position is typed and never passes through this field.
 */
class MangaRequestedPageTest {

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    @Test
    fun `paging back into a finished chapter keeps the page it landed on`() = runTest {
        onFinishedChapter { model, finished ->
            val pages = loadedPages(finished, 10)
            model.onPageSelected(pages[5])
            becameCurrent(model, finished)
            finished.requestedPage
        } shouldBe 5
    }

    /** Reached going back, a split page's second half is the first page the reader sees of it. */
    @Test
    fun `a split page's second half reports its own page`() = runTest {
        onFinishedChapter { model, _ ->
            val current = model.state.value.viewerChapters!!.currChapter
            val pages = loadedPages(current, 10)
            model.onPageSelected(pages[2])
            model.onPageSelected(InsertPage(pages[1]))
            current.requestedPage
        } shouldBe 1
    }

    @Test
    fun `picking a finished chapter opens it at its start`() = runTest {
        onFinishedChapter { model, finished ->
            // The page it ended on, which every save of the session wrote here.
            finished.requestedPage = 9
            model.loadNewChapterFromDialog(finished.chapter)
            becameCurrent(model, finished)
            finished.requestedPage
        } shouldBe 0
    }

    @Test
    fun `changing mode during renderer discovery opens the replacement on the same page`() = runTest {
        onFinishedChapter { model, _ ->
            val current = model.state.value.viewerChapters!!.currChapter
            model.onPageSelected(loadedPages(current, 10)[5])
            val discovery = CompletableDeferred<Unit>()
            val opened = mutableListOf<MutableList<Int>>()
            val binding = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                model.bindMangaViewer(
                    selectRenderer = { discovery.await() },
                    install = { opened += mutableListOf<Int>() },
                    deliver = { opened.last() += it.currChapter.requestedPage },
                )
            }

            model.setMangaReadingMode(ReadingMode.WEBTOON)
            awaitWebtoon(model)
            val _ = discovery.complete(Unit)
            testScheduler.runCurrent()
            binding.cancel()
            opened.single()
        } shouldBe listOf(5)
    }

    // A page turn's save is held back for a moment, so the stored page still lags it here. The reload lands
    // before virtual time moves, so the held save is never skipped forward while they wait.
    @Test
    fun `a reading mode change right after a page turn reopens on that page`() = runTest {
        onFinishedChapter { model, _ ->
            val current = model.state.value.viewerChapters!!.currChapter
            model.onPageSelected(loadedPages(current, 10)[5])
            model.setMangaReadingMode(ReadingMode.WEBTOON)
            awaitWebtoon(model)
            current.requestedPage
        } shouldBe 5
    }

    @Test
    fun `an orientation change right after a page turn reopens on that page`() = runTest {
        onFinishedChapter { model, _ ->
            val current = model.state.value.viewerChapters!!.currChapter
            model.onPageSelected(loadedPages(current, 10)[5])
            val pages = mutableListOf<Int>()
            val binding = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                model.bindMangaViewer(
                    selectRenderer = {},
                    install = { pages.clear() },
                    deliver = { pages += it.currChapter.requestedPage },
                )
            }
            model.setMangaOrientationType(ReaderOrientation.PORTRAIT)
            settled(model) { it.manga?.readerOrientation == ReaderOrientation.PORTRAIT.flagValue.toLong() }
            testScheduler.runCurrent()
            binding.cancel()
            pages
        } shouldBe listOf(5)
    }

    // In incognito the stored page never moves, so once the held save settles only the page on screen is left.
    @Test
    fun `a reading mode change in incognito after the save settles reopens on the page on screen`() = runTest {
        MangaReaderViewModelHarness.create().use { harness ->
            val manga = harness.manga(1L, source = 100L, title = "Series")
            harness.chapter(20L, manga, 2.0)
            harness.open(manga, chapterId = 20L, incognito = setOf(100L)) { model, state ->
                val current = state.viewerChapters!!.currChapter
                model.onPageSelected(loadedPages(current, 10)[5])
                currentCoroutineContext()[TestCoroutineScheduler]!!.advanceUntilIdle()
                model.setMangaReadingMode(ReadingMode.WEBTOON)
                awaitWebtoon(model)
                current.requestedPage
            }
        } shouldBe 5
    }

    private suspend fun awaitWebtoon(model: ReaderViewModel) {
        settled(model) { it.manga?.readingMode == ReadingMode.WEBTOON.flagValue.toLong() }
    }

    /** Chapter 1 read, opened on chapter 2 with Resume reading position off; [probe] gets chapter 1. */
    private suspend fun <T> onFinishedChapter(probe: suspend (ReaderViewModel, ReaderChapter) -> T): T =
        MangaReaderViewModelHarness.create().use { harness ->
            val manga = harness.manga(1L, source = 100L, title = "Series")
            harness.chapter(10L, manga, 1.0, read = true)
            harness.chapter(20L, manga, 2.0)
            harness.open(manga, chapterId = 20L) { model, state ->
                probe(model, state.viewerChapters!!.prevChapter!!)
            }
        }

    /** Waits for [chapter] to be the current one, then for the model's own collector of that change. */
    private suspend fun becameCurrent(model: ReaderViewModel, chapter: ReaderChapter) {
        settled(model) { it.viewerChapters?.currChapter?.chapter?.id == chapter.chapter.id }
        currentCoroutineContext()[TestCoroutineScheduler]!!.runCurrent()
    }
}
