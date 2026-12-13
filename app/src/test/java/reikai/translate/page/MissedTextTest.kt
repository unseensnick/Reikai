package reikai.translate.page

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.page.image.Box

class MissedTextTest {

    // A 720 x 1500 page with one region over x 180 to 360, y 150 to 300
    private val region = PageRegion(PageBox(0.25f, 0.1f, 0.5f, 0.2f), "x", "BUBBLE.", letterBox = null)

    @ParameterizedTest(name = "a box on no text reading {0}")
    @CsvSource("工程單位, false", "快點, true")
    fun `a box on no text goes only when a box on text already holds its original`(original: String, kept: Boolean) {
        // The caption's line at 300..315 px; one box on it, one 100 px above it over the art
        val lines = listOf(Box(100, 300, 400, 315))
        val onText = PageRegion(PageBox(0.1f, 0.19f, 0.6f, 0.22f), "對於公路，工程單位也", "Engineers", letterBox = null)
        val stray = PageRegion(PageBox(0.1f, 0.12f, 0.6f, 0.14f), original, "Units", letterBox = null)

        val regions = MissedText.withoutStrays(listOf(onText, stray), lines, 1000, 1500)

        (stray in regions) shouldBe kept
    }

    // Two lines of a caption, 30 px glyphs at y 300 to 370, on a 720 x 1500 page; the region spans x 72 to 432
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "on its text, '', 290, 320, true, true",
        "drifted above its text by under a glyph, '', 250, 280, true, true",
        "drifted a glyph above its text, '', 240, 270, true, true",
        "a glyph and a fifth above its text, '', 234, 264, true, false",
        "over bare art, '', 150, 200, true, false",
        "over bare art with an original, ドン, 150, 200, true, true",
        "on a page the detector found no text on, '', 150, 200, false, true",
    )
    fun `a region with no original and no text within a glyph of it was invented, and goes`(
        case: String,
        original: String,
        top: Int,
        bottom: Int,
        detected: Boolean,
        kept: Boolean,
    ) {
        val lines = listOf(Box(100, 300, 400, 330), Box(100, 340, 400, 370)).takeIf { detected }.orEmpty()
        val read = PageRegion(PageBox(0.1f, top / 1500f, 0.6f, bottom / 1500f), original, "THUD", letterBox = null)

        val regions = MissedText.withoutInvented(listOf(read), lines, 720, 1500)

        (read in regions) shouldBe kept
    }

    @Test
    fun `a note's first row, run by the detector into a bubble's line, stays with the note`() {
        // The first line runs from under the region out to the note; the note's next line sits a row lower
        val lines = listOf(Box(200, 280, 440, 310), Box(380, 380, 440, 460))

        val blocks = MissedText.findBeside(lines, listOf(region), 720, 1500).blocks

        blocks.any { 280 in it.top until it.bottom && 400 in it.left until it.right } shouldBe true
    }
}
