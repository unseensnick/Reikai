package reikai.translate.page

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import reikai.translate.page.image.Box

class MissedTextTest {

    // A 720 x 1500 page with one region over x 180 to 360, y 150 to 300
    private val region = PageRegion(PageBox(0.25f, 0.1f, 0.5f, 0.2f), "x", "BUBBLE.", letterBox = null)

    @Test
    fun `a note's first row, run by the detector into a bubble's line, stays with the note`() {
        // The first line runs from under the region out to the note; the note's next line sits a row lower
        val lines = listOf(Box(200, 280, 440, 310), Box(380, 380, 440, 460))

        val blocks = MissedText.findBeside(lines, listOf(region), 720, 1500).blocks

        blocks.any { 280 in it.top until it.bottom && 400 in it.left until it.right } shouldBe true
    }
}
