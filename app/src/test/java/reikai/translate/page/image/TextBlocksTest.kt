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
            bubbles += Box(10, 10, 54, 90)
            line(20, 20, 28, 80)
            line(32, 20, 38, 80)
            line(52, 20, 58, 80)
        }

        page.blocks().map { it.bubble to it.paper }.distinct() shouldBe listOf(Box(10, 10, 54, 90) to null)
    }

    // Columns that come within the text's halo of their balloon's frame cut its paper into strips; it is still one balloon
    @Test
    fun `a balloon its columns come near the frame of is one balloon`() {
        val page = Page(background = 150).apply {
            paper(10, 10, 58, 90)
            line(20, 14, 28, 86)
            line(40, 14, 48, 86)
        }

        page.blocks().map { it.balloon } shouldBe listOf(Box(12, 12, 56, 88))
    }

    // A shout breaking through a gap in its balloon's frame, beside the text: the halo there opens onto the white panel
    // round the balloon, and the balloon stays a balloon rather than one paper with the panel
    @Test
    fun `a gap in a balloon's frame beside its text keeps it apart from the panel`() {
        val page = Page(background = 150).apply {
            paper(10, 10, 200, 190)
            bubble(20, 20, 68, 100)
            for (y in 40 until 60) for (x in 66 until 68) gray[y * width + x] = 255
            line(40, 28, 48, 92)
            line(56, 30, 64, 90)
        }

        page.blocks().map { it.balloon } shouldBe listOf(Box(22, 22, 66, 98))
    }

    // A line just outside a balloon's frame is nearest its paper all the same; the balloon is still one, the line is not in it
    @Test
    fun `text just outside a balloon leaves it a balloon and is not in it`() {
        val page = Page(background = 150).apply {
            paper(10, 10, 58, 90)
            line(20, 20, 28, 80)
            line(40, 20, 48, 80)
            line(66, 20, 72, 80)
        }

        page.blocks().filter { it.balloon != null }.map { it.box.left to it.balloon } shouldBe
            listOf(20 to Box(12, 12, 56, 88))
    }

    // Two titles far apart on a white panel: the box round both takes in most of the panel, their own text does not
    @Test
    fun `two titles far apart on a white panel are no balloon`() {
        val page = Page(width = 800, height = 400, background = 150).apply {
            paper(10, 10, 390, 190)
            line(20, 20, 28, 60)
            line(340, 140, 348, 180)
        }

        page.blocks().map { it.balloon } shouldBe listOf(null, null)
    }

    // Two short lines on white paper: in two balloons ringed in ink on a white panel (the panel between them), in two on
    // grey art (ink with no light in it), in sky a 2 px speed line cuts in two (with a speck of dirt and a dark mark
    // inside the first paper), or in sky a bundle of three speed lines cuts (slivers of sky between, too thin to be a
    // paper of their own, nor a fan of them a glyph and more apart, as no sliver is round both), or where the first text's glyph ink runs past its box up to the line (text, not ink). Only
    // the balloons are two speakers whatever a read says
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "two balloons on a panel, panel, true",
        "two balloons on art, art, true",
        "sky a speed line cuts, sky, false",
        "sky a bundle of speed lines cuts, bundle, false",
        "sky a fan of speed lines a glyph and more apart cuts, fan, false",
        "sky a line cuts that glyph ink past the text's box runs up to, stroke, false",
    )
    fun `two papers with two walls or art between are apart, with one thin line not`(
        case: String,
        scene: String,
        apart: Boolean,
    ) {
        val page = Page(background = 150).apply {
            when (scene) {
                "panel" -> {
                    paper(5, 5, 395, 195)
                    bubble(20, 20, 120, 180)
                    bubble(140, 20, 240, 180)
                }
                "art" -> {
                    paper(20, 20, 120, 180)
                    paper(140, 20, 240, 180)
                }
                "sky" -> {
                    paper(10, 10, 250, 190)
                    wall(129, 10, 131, 190)
                    gray[100 * width + 100] = 0
                    wall(80, 95, 90, 105)
                }
                "bundle" -> {
                    paper(10, 10, 250, 190)
                    for (x in listOf(124, 128, 132)) wall(x, 10, x + 2, 190)
                }
                "fan" -> {
                    paper(10, 10, 250, 190)
                    for (x in listOf(108, 124, 140, 156)) wall(x, 10, x + 2, 190)
                }
                else -> {
                    paper(10, 10, 250, 190)
                    wall(126, 10, 128, 190)
                }
            }
            if (scene == "stroke") {
                line(90, 96, 120, 104)
                wall(120, 96, 126, 104)
            } else {
                line(60, 90, 68, 110)
            }
            line(180, 90, 188, 110)
        }

        page.blocks().map { it.apartFrom.isNotEmpty() } shouldBe listOf(apart, apart)
    }

    // A sound effect of two big strokes ringed in white a few pixels wide, on a page whose speech is small: the ring is
    // paper cut close round its text, but round lettering over twice and a half the page's glyph, an outline and no balloon
    @Test
    fun `a sound effect's white outline is no balloon`() {
        val page = Page(background = 150).apply {
            for (y in 36 until 144) for (x in 36 until 96) gray[y * width + x] = 255
            line(40, 40, 64, 140)
            line(68, 40, 92, 140)
            for (x in listOf(300, 320, 340)) {
                line(x, 40, x + 8, 60)
                line(x, 100, x + 8, 120)
            }
        }

        page.blocks().single { it.box.left == 40 }.paper shouldBe Paper(Box(36, 36, 96, 144), isBalloon = false)
    }

    // Columns 20 px wide, each with room round it; ruby is 10 px wide right beside one, a logo's line 60 px
    @ParameterizedTest(name = "{0} speech, {1} ruby, {2} display: {3}")
    @CsvSource(
        "0, 0, 0, 20",
        "5, 0, 0, 20",
        "3, 7, 0, 20",
        "6, 0, 3, 20",
        "8, 0, 4, 20",
        "12, 0, 5, 20",
        "6, 10, 3, 20",
        "0, 0, 3, 60",
    )
    fun `the speech glyph leaves out furigana, by the line it runs along, and no speech beside logos`(
        speech: Int,
        ruby: Int,
        display: Int,
        glyph: Int,
    ) {
        val columns = (0 until speech).map { Box(100 * it, 0, 100 * it + 20, 200) }
        val beside = (0 until ruby).map {
            Box(20, 60 * (it / speech), 30, 60 * (it / speech) + 40).right(100 * (it % speech))
        }
        val logos = (0 until display).map { Box(200 * it, 400, 200 * it + 60, 700) }

        TextBlocks.speechGlyphOf(columns + beside + logos) shouldBe glyph
    }

    // Beside a column 20 px wide and 200 long
    @ParameterizedTest(name = "{0}: {5}")
    @CsvSource(
        "along part of it, 20, 40, 30, 80, 20",
        "nearly as thick, 20, 40, 34, 80, 17",
        "a column's width away, 41, 40, 51, 80, 15",
        "further off than it is thick, 29, 40, 37, 80, 14",
        "too thin for its text, 20, 40, 27, 80, 13",
        "past its end, 20, 190, 30, 230, 15",
        "longer than it, 20, 0, 30, 220, 15",
        "across it, 20, 40, 60, 50, 15",
    )
    fun `a line is furigana only right beside a thicker one, along part of its length`(
        case: String,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        glyph: Int,
    ) {
        TextBlocks.speechGlyphOf(listOf(Box(0, 0, 20, 200), Box(left, top, right, bottom))) shouldBe glyph
        // Lines across the page, the furigana under them
        TextBlocks.speechGlyphOf(listOf(Box(0, 0, 200, 20), Box(top, left, bottom, right))) shouldBe glyph
    }

    // Counted as furigana the credits would leave the title as the page's speech, and it would be painted over
    @Test
    fun `small print beside a title's columns is not its furigana`() {
        val title = listOf(Box(300, 100, 400, 1000), Box(420, 100, 520, 1000))
        val credits = listOf(230, 265, 525, 560).map { Box(it, 100, it + 30, 400) }

        TextBlocks.speechGlyphOf(title + credits) shouldBe 30
    }

    private fun Box.right(by: Int) = Box(left + by, top, right + by, bottom)

    // A ruby-heavy page: furigana half the size of its text drags the median of all lines down, so a balloon of shouting
    // twice the size of speech would read as display lettering against it; against the page's speech it is a balloon
    @Test
    fun `a shout balloon on a ruby-heavy page is still a balloon`() {
        val page = Page(background = 150).apply {
            paper(10, 10, 58, 90)
            line(26, 20, 42, 80)
            for (x in listOf(300, 320, 340)) line(x, 20, x + 8, 60)
            for (x in listOf(290, 310, 330, 350)) line(x, 20, x + 4, 40)
        }

        page.blocks().single { it.box.left == 26 }.balloon shouldBe Box(12, 12, 56, 88)
    }
}
