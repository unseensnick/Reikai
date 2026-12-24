package reikai.presentation.reader

import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.coVerify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers

/**
 * Finishing a manga chapter whose read mark the database refuses: the trackers hear nothing and its download is
 * not lined up for removal, since the chapter is still unread here. NovelChapterFinishTest holds the novel half.
 */
class MangaFailedReadMarkTest {

    private val queuedForRemoval = mutableListOf<Long>()

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    @Test
    fun `finishing a chapter whose mark fails tells no tracker and removes no download`() = runTest {
        onFirstChapter(marksFail = true) { harness, model ->
            harness.settle(model) { finish(model) }

            pushes(harness) shouldBe 0
            queuedForRemoval shouldBe emptyList()
        }
    }

    @Test
    fun `finishing it again once the mark can land tells the trackers`() = runTest {
        onFirstChapter(marksFail = true) { harness, model ->
            harness.settle(model) { finish(model) }
            harness.allowReadMarks()
            harness.settle(model) { finish(model) }

            harness.stored(10L).read shouldBe true
            pushes(harness) shouldBe 1
        }
    }

    @Test
    fun `skipping past a chapter whose mark fails tells no tracker`() = runTest {
        onFirstChapter(marksFail = true) { harness, model ->
            harness.settle(model) { val _ = model.loadNextChapter() }

            pushes(harness) shouldBe 0
        }
    }

    @Test
    fun `finishing a chapter whose mark lands tells the trackers and lines its download up for removal`() = runTest {
        onFirstChapter(marksFail = false) { harness, model ->
            harness.settle(model) { finish(model) }

            pushes(harness) shouldBe 1
            queuedForRemoval shouldContainExactly listOf(10L)
        }
    }

    private fun finish(model: ReaderViewModel) {
        model.onPageSelected(loadedPages(model.state.value.viewerChapters!!.currChapter, 2)[1])
    }

    private fun pushes(harness: MangaReaderViewModelHarness): Int {
        val numbers = mutableListOf<Double>()
        coVerify(atLeast = 0) { val _ = harness.trackChapter.await(any(), any(), capture(numbers), any()) }
        return numbers.size
    }

    private suspend fun onFirstChapter(
        marksFail: Boolean,
        probe: suspend (MangaReaderViewModelHarness, ReaderViewModel) -> Unit,
    ) = MangaReaderViewModelHarness.create().use { harness ->
        val manga = harness.manga(1L, source = 100L, title = "Series")
        harness.chapter(10L, manga, 1.0)
        harness.chapter(20L, manga, 2.0)
        if (marksFail) harness.refuseReadMarks()
        harness.open(
            manga,
            chapterId = 10L,
            preferences = mapOf("remove_after_read_slots" to 0, "mark_read_on_skip" to true),
            onEnqueueDelete = { chapters -> queuedForRemoval += chapters.map { it.id } },
        ) { model, _ -> probe(harness, model) }
    }
}
