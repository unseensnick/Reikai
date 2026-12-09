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

    @Test
    fun `a note's first row, run by the detector into a bubble's line, stays with the note`() {
        // The first line runs from under the region out to the note; the note's next line sits a row lower
        val lines = listOf(Box(200, 280, 440, 310), Box(380, 380, 440, 460))

        val blocks = MissedText.findBeside(lines, listOf(region), 720, 1500).blocks

        blocks.any { 280 in it.top until it.bottom && 400 in it.left until it.right } shouldBe true
    }
}
