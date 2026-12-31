package reikai.presentation.reader

import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter

class WebGpuSplitPagesTest {
    private val splits = WebGpuSplitPages()
    private val first = ReaderPage(1).also { it.chapter = ReaderChapter(Chapter.create()) }

    @Test
    fun `decoding a first half again keeps the second half already on screen`() {
        val shown = splits.split(first)

        splits.split(first) shouldBe shown
    }

    @Test
    fun `a reload at the same chapter and page number does not inherit a split`() {
        val replacement = ReaderPage(first.index).also { it.chapter = first.chapter }
        val _ = splits.split(first)

        splits[replacement] shouldBe null
    }

    @Test
    fun `resetting settings invalidates a queued second half even when its parent stays loaded`() {
        val old = splits.split(first)

        splits.clear()

        splits[first] shouldBe null
        (splits.split(first) === old) shouldBe false
    }
}
