package reikai.presentation.reader

import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import tachiyomi.domain.library.service.LibraryPreferences

/**
 * The manga finish asks whether a chapter is read of the row as stored, as the novel finish does:
 * mark duplicate read writes a copy read there and not in the chapters the reader loaded at open.
 * One entry lists chapter 5 by group "x" (50) and by group "y" (51), then chapter 6 (60).
 */
class MangaStoredReadStateTest {

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    @Test
    fun `reading a copy marked read with its twin keeps it read`() = runTest {
        onFinishedFive(slots = -1) { harness, model ->
            harness.settle(model) {
                val _ = model.loadNextChapter()
                val copy = model.state.value.viewerChapters!!.currChapter
                model.onPageSelected(loadedPages(copy, 10)[3])
                model.flushProgress()
            }
            harness.stored(51L).read
        } shouldBe true
    }

    /** Every resume gate reads the chapter the reader holds, so a pick of the copy opens it at its start. */
    @Test
    fun `the copy marked read with its twin is read in the chapters the reader holds`() = runTest {
        onFinishedFive(slots = -1) { _, model ->
            model.getChapters().first { it.chapter.id == 51L }.chapter.read
        } shouldBe true
    }

    @Test
    fun `finishing the next chapter retires the copy marked read with its twin`() = runTest {
        val queued = mutableSetOf<Long>()
        onFinishedFive(slots = 1, onEnqueueDelete = { chapters ->
            chapters.forEach { queued += it.id }
        }) { harness, model ->
            // Straight from 5 to 6, as with Skip duplicates off the copy is stepped over by a pick.
            model.loadNewChapterFromDialog(model.getChapters().first { it.chapter.id == 60L }.chapter)
            settled(model) { it.viewerChapters?.currChapter?.chapter?.id == 60L }
            val six = model.state.value.viewerChapters!!.currChapter
            harness.settle(model) { model.onPageSelected(loadedPages(six, 2)[1]) }
        }
        queued shouldContain 51L
    }

    /** Marked on the details screen, so nothing marked the chapter the reader holds. */
    @Test
    fun `reading a chapter marked read outside the reader keeps it read`() = runTest {
        opened(chapterId = 50L, slots = -1) { harness, model ->
            harness.setRead(50L, read = true)
            val five = model.state.value.viewerChapters!!.currChapter
            check(!five.chapter.read) { "The reader heard of the mark" }
            harness.settle(model) {
                model.onPageSelected(loadedPages(five, 10)[3])
                model.flushProgress()
            }
            harness.stored(50L).read
        } shouldBe true
    }

    /** Kept as a decision, it would stop a server or a migration from marking the chapter read later. */
    @Test
    fun `paging an unread chapter back to its start is no mark as unread`() = runTest {
        opened(chapterId = 50L, slots = -1) { harness, model ->
            val five = model.state.value.viewerChapters!!.currChapter
            harness.settle(model) {
                model.onPageSelected(loadedPages(five, 10)[3])
                model.flushProgress()
            }
            harness.settle(model) {
                model.onPageSelected(loadedPages(five, 10)[0])
                model.flushProgress()
            }
            harness.stored(50L).let { it.lastPageRead to it.match.explicitUnread }
        } shouldBe (0 to false)
    }

    @Test
    fun `finishing the next chapter retires one marked read outside the reader`() = runTest {
        val queued = mutableSetOf<Long>()
        opened(chapterId = 60L, slots = 1, onEnqueueDelete = { chapters ->
            chapters.forEach { queued += it.id }
        }) { harness, model ->
            harness.setRead(51L, read = true)
            check(!model.getChapters().first { it.chapter.id == 51L }.chapter.read) { "The reader heard of the mark" }
            val six = model.state.value.viewerChapters!!.currChapter
            harness.settle(model) { model.onPageSelected(loadedPages(six, 2)[1]) }
        }
        queued shouldContain 51L
    }

    /** The chapters the reader holds keep their place too, and a finished one reopened at its end is read at once. */
    @Test
    fun `a finished chapter marked unread from the sheet reopens at its start`() = runTest {
        onFinishedFive(slots = -1) { harness, model ->
            val five = model.state.value.viewerChapters!!.currChapter
            harness.settle(model) { val _ = model.loadNextChapter() }
            harness.settle(model) { model.setChapterReadStatus(listOf(harness.stored(50L)), read = false) }
            harness.settle(model) { val _ = model.loadPreviousChapter() }
            check(model.state.value.viewerChapters!!.currChapter === five) { "The reader did not go back" }
            five.requestedPage
        } shouldBe 0
    }

    /** A viewer built again, as a rotation or a reading mode change does, lands on the page it was on and names it. */
    @Test
    fun `a chapter marked unread on its last page stays unread when the viewer lands on it again`() = runTest {
        onFinishedFive(slots = -1) { harness, model ->
            val five = model.state.value.viewerChapters!!.currChapter
            harness.settle(model) { model.setChapterReadStatus(listOf(harness.stored(50L)), read = false) }
            harness.settle(model) { model.onPageSelected(five.pages!![1]) }
            harness.stored(50L).read
        } shouldBe false
    }

    @Test
    fun `marking another chapter leaves the one on screen unread when the viewer lands on it again`() = runTest {
        onFinishedFive(slots = -1) { harness, model ->
            val five = model.state.value.viewerChapters!!.currChapter
            harness.settle(model) { model.setChapterReadStatus(listOf(harness.stored(50L)), read = false) }
            harness.settle(model) { model.setChapterReadStatus(listOf(harness.stored(60L)), read = true) }
            harness.settle(model) { model.onPageSelected(five.pages!![1]) }
            harness.stored(50L).read
        } shouldBe false
    }

    @Test
    fun `a chapter marked unread on its last page is read again once the reader turns back to it`() = runTest {
        onFinishedFive(slots = -1) { harness, model ->
            val five = model.state.value.viewerChapters!!.currChapter
            harness.settle(model) { model.setChapterReadStatus(listOf(harness.stored(50L)), read = false) }
            harness.settle(model) {
                model.onPageSelected(five.pages!![0])
                model.onPageSelected(five.pages!![1])
            }
            harness.stored(50L).read
        } shouldBe true
    }

    private suspend fun <T> onFinishedFive(
        slots: Int,
        onEnqueueDelete: (List<tachiyomi.domain.chapter.model.Chapter>) -> Unit = {},
        probe: suspend (MangaReaderViewModelHarness, ReaderViewModel) -> T,
    ): T = opened(chapterId = 50L, slots, onEnqueueDelete) { harness, model ->
        val five = model.state.value.viewerChapters!!.currChapter
        harness.settle(model) { model.onPageSelected(loadedPages(five, 2)[1]) }
        probe(harness, model)
    }

    private suspend fun <T> opened(
        chapterId: Long,
        slots: Int,
        onEnqueueDelete: (List<tachiyomi.domain.chapter.model.Chapter>) -> Unit = {},
        probe: suspend (MangaReaderViewModelHarness, ReaderViewModel) -> T,
    ): T = MangaReaderViewModelHarness.create().use { harness ->
        val manga = harness.manga(1L, source = 100L, title = "Series")
        harness.chapter(50L, manga, 5.0, scanlator = "x", name = "Chapter 5")
        harness.chapter(51L, manga, 5.0, scanlator = "y", name = "Ch. 5")
        harness.chapter(60L, manga, 6.0, scanlator = "x", name = "Chapter 6")
        harness.open(
            manga,
            chapterId = chapterId,
            preferences = mapOf(
                "remove_after_read_slots" to slots,
                "mark_duplicate_read_chapter_read" to setOf(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_EXISTING),
            ),
            onEnqueueDelete = onEnqueueDelete,
        ) { model, _ -> probe(harness, model) }
    }
}
