package reikai.translate.page.image

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class TextBlocksTest {

    /** A white page with dark bubble outlines, and the text lines the detector would mark, inked into the page. */
    private class Page(val width: Int = 400, val height: Int = 200, background: Int = 255) {
        val gray = IntArray(width * height) { background }
        val lines = mutableListOf<Box>()
        val bubbles = mutableListOf<Box>()

        fun wall(left: Int, top: Int, right: Int, bottom: Int) {
            for (y in top until bottom) {
                for (x in left until right) gray[y * width + x] = 0
            }
        }

        // White paper inside an ink outline
        fun paper(left: Int, top: Int, right: Int, bottom: Int) {
            for (y in top until bottom) {
                for (x in left until right) gray[y * width + x] = 255
            }
            bubble(left, top, right, bottom)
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
            lines += Box(left, top, right, bottom)
            for (y in top until bottom) {
                for (x in left until right) gray[y * width + x] = 40
            }
        }

        fun blocks() = TextBlocks.of(gray, lines, bubbles, width, height)
    }

    // One drawn bubble with two columns 90 px apart, which the paper alone splits into two speakers, and a 3 px speck
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        no bubble detected round them             | ''                          | 140 -, 40 -
        a detected bubble round both columns      | 10 10 190 90                | 40 10
        a detected bubble round one column        | 10 10 100 90                | 140 -, 40 10
        a smaller bubble in a larger one          | 10 10 190 90; 120 15 170 85 | 140 120, 40 10
        a detected bubble round the speck alone   | 60 140 80 160               | 140 -, 40 -""",
    )
    fun `the lines inside one detected bubble are one block that names it, the rest grouped by the paper`(
        case: String,
        bubbles: String,
        blocks: String,
    ) {
        val page = Page().apply {
            bubble(10, 10, 190, 90)
            line(40, 30, 48, 70)
            line(140, 30, 148, 70)
            line(68, 148, 71, 151)
            this.bubbles += bubbles.split(";").filter { it.isNotBlank() }.map { b ->
                b.trim().split(" ").map(String::toInt).let { Box(it[0], it[1], it[2], it[3]) }
            }
        }

        page.blocks().joinToString { "${it.box.left} ${it.bubble?.left ?: "-"}" } shouldBe blocks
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
    fun `a bubble in a row above is read before one below, though it is on the left`() {
        val page = Page(height = 400).apply {
            bubble(10, 10, 90, 90)
            bubble(210, 250, 290, 330)
            line(40, 30, 48, 70)
            line(240, 270, 248, 310)
        }

        page.blocks().map { it.box.left } shouldBe listOf(40, 240)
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
    // Lines 8 wide, so two glyphs is a 16 px gap: 54 is exactly two glyphs past the first line's right edge, 55 one more
    @CsvSource("44, 1", "54, 1", "55, 2", "150, 2")
    fun `text more than two glyphs apart in one bubble is two blocks`(second: Int, blocks: Int) {
        val page = Page().apply {
            bubble(10, 10, 190, 90)
            line(30, 30, 38, 70)
            line(second, 30, second + 8, 70)
        }

        page.blocks().size shouldBe blocks
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "columns of one size, read whole                 | 10,10,20,60;30,10,40,60                     | 3,3,47,67",
            "columns of two sizes, right one first           | 10,10,20,60;30,10,50,60                     | 19,0,61,71;3,3,27,67",
            "five rows, top one first                        | 0,0,40,8;0,10,40,18;0,20,40,28;0,30,40,38;0,40,40,48 | 0,0,46,14;0,4,46,24;0,14,46,34;0,24,46,44;0,34,46,54",
        ],
    )
    fun `a block's crops grow each line to its glyphs and cut it up only when one read would go wrong`(
        case: String,
        lines: String,
        crops: String,
    ) {
        fun boxes(
            text: String,
        ) = text.split(';').map { b -> b.split(',').map { it.trim().toInt() }.let { Box(it[0], it[1], it[2], it[3]) } }
        val block = TextBlock(Box(0, 0, 0, 0), boxes(lines))

        block.crops(width = 100, height = 100) shouldBe boxes(crops)
    }

    // Lines 8 wide: a column at 122 is under two glyphs from the first, at 124 exactly two (a 1926 caption's columns), at
    // 125 past two
    @ParameterizedTest(name = "second column at {1}, wall between: {0}")
    @CsvSource("false, 122, 1", "true, 122, 2", "false, 124, 1", "false, 125, 2")
    fun `text on art joins lines up to two glyphs apart, never across dark ink between them`(
        walled: Boolean,
        second: Int,
        blocks: Int,
    ) {
        val page = Page(background = 150).apply {
            line(100, 30, 108, 70)
            line(second, 30, second + 8, 70)
            if (walled) wall(112, 0, 118, 200)
        }

        page.blocks().size shouldBe blocks
    }

    // On mid-grey art, two columns of text on white paper ringed in ink: a balloon cut close round them is one the bubble
    // detector missed; a white panel under them, far larger than their box, is no balloon
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "a balloon cut close round the text, 58, 90, true",
        "a white panel, 160, 150, false",
        "the art, 0, 0, false",
    )
    fun `text on light paper cut close round it is marked as a balloon's`(
        case: String,
        right: Int,
        bottom: Int,
        walled: Boolean,
    ) {
        val page = Page(background = 150).apply {
            if (right > 0) paper(10, 10, right, bottom)
            line(20, 20, 28, 80)
            line(40, 20, 48, 80)
        }

        (page.blocks().single().balloon != null) shouldBe walled
    }

    // A line whose middle falls outside the detected bubble round the rest, on that bubble's own paper, is its bubble's
    @Test
    fun `a balloon's paper over a detected bubble is that bubble`() {
        val page = Page(background = 150).apply {
            paper(10, 10, 62, 90)
            bubbles += Box(12, 12, 30, 88)
            line(20, 20, 28, 80)
            line(32, 20, 38, 80)
            line(42, 20, 48, 80)
        }

        page.blocks().map { it.bubble to it.balloon }.distinct() shouldBe listOf(Box(12, 12, 30, 88) to null)
    }
}
