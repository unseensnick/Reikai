package reikai.translate.page.image

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class TextBlocksTest {

    /** A white page with dark bubble outlines, and the text lines the detector would mark, inked into the page. */
    private class Page(val width: Int = 400, val height: Int = 200, background: Int = 255) {
        val gray = IntArray(width * height) { background }
        val core = BooleanArray(width * height)

        fun wall(left: Int, top: Int, right: Int, bottom: Int) {
            for (y in top until bottom) {
                for (x in left until right) gray[y * width + x] = 0
            }
        }

        fun bubble(left: Int, top: Int, right: Int, bottom: Int) {
            for (y in top until bottom) {
                for (x in left until right) {
                    val edge = x < left + 2 || x >= right - 2 || y < top + 2 || y >= bottom - 2
                    if (edge) gray[y * width + x] = 0
                }
            }
        }

        fun line(left: Int, top: Int, right: Int, bottom: Int) {
            for (y in top until bottom) {
                for (x in left until right) {
                    core[y * width + x] = true
                    gray[y * width + x] = 40
                }
            }
        }

        fun blocks() = TextBlocks.of(gray, core, width, height)
    }

    @Test
    fun `each bubble's text is its own block, the right one read first`() {
        val page = Page().apply {
            bubble(10, 10, 90, 90)
            bubble(110, 10, 190, 90)
            line(40, 30, 48, 70)
            line(140, 30, 148, 70)
        }

        page.blocks().map { it.box.left } shouldBe listOf(140, 40)
    }

    @Test
    fun `a line the detector ran across two bubbles comes apart at the outline between them`() {
        val page = Page().apply {
            bubble(10, 10, 90, 90)
            bubble(110, 10, 190, 90)
            line(40, 45, 160, 53)
        }

        page.blocks().size shouldBe 2
    }

    @ParameterizedTest(name = "second line at {0}: {1} block(s)")
    @CsvSource("44, 1", "150, 2")
    fun `text more than two glyphs apart in one bubble is two blocks`(second: Int, blocks: Int) {
        val page = Page().apply {
            bubble(10, 10, 190, 90)
            line(30, 30, 38, 70)
            line(second, 30, second + 8, 70)
        }

        page.blocks().size shouldBe blocks
    }

    @ParameterizedTest(name = "wall between: {0}")
    @CsvSource("false, 1", "true, 2")
    fun `text on art joins close lines, never across dark ink between them`(walled: Boolean, blocks: Int) {
        val page = Page(background = 150).apply {
            line(100, 30, 108, 70)
            line(122, 30, 130, 70)
            if (walled) wall(112, 0, 118, 200)
        }

        page.blocks().size shouldBe blocks
    }
}
