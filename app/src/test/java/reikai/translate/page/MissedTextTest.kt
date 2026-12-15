package reikai.translate.page

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.page.image.Box

class MissedTextTest {

    // A 720 x 1500 page with one region over x 180 to 360, y 150 to 300
    private val region = PageRegion(PageBox(0.25f, 0.1f, 0.5f, 0.2f), "x", "BUBBLE.", letterBox = null)

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "off its text and repeating a box on text, 工程單位, 0.12, 0.14, true",
        "off its text and repeating nothing, 快點, 0.12, 0.14, false",
        "off its text with no original, '', 0.12, 0.14, false",
        "on its text and repeating another box on text, 工程單位, 0.2, 0.21, false",
    )
    fun `a box is a stray only off the detected text and repeating a box on it`(
        case: String,
        original: String,
        top: Float,
        bottom: Float,
        stray: Boolean,
    ) {
        // The caption's line at 300..315 px on a 1000 x 1500 page, and one box on it
        val lines = listOf(Box(100, 300, 400, 315))
        val onText = PageRegion(PageBox(0.1f, 0.19f, 0.6f, 0.22f), "對於公路，工程單位也", "Engineers", letterBox = null)
        val region = PageRegion(PageBox(0.1f, top, 0.6f, bottom), original, "Units", letterBox = null)

        MissedText.isStray(region, listOf(onText, region), lines, 1000, 1500) shouldBe stray
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "the same words, 行く, 行く, true",
        "a line of a longer text, 来ました!!, 来ました!!/救急車到着です!!, true",
        "the same kana out of order, ものや, やもの, false",
        "kana shared with another line, 好きなものや, 嫌いなものがわかりやすい, false",
        "no original, Hola, Hola, false",
        "small kana read plain, いねぇ…, ボスがいねえ…, true",
        "a long-vowel mark read past, パーティなのに, パーティーなのに, true",
    )
    fun `a text is within another only as its characters run there in order`(
        case: String,
        text: String,
        other: String,
        within: Boolean,
    ) {
        MissedText.within(text, other.replace('/', '\n')) shouldBe within
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "the same text, one box inside the other | 私の家も報酬は | 0.12 | 1",
            "the same text in two bubbles apart | 私の家も報酬は | 0.5 | 2",
            "a line of the other's text, overlapping | 報酬は | 0.12 | 1",
            "a line under three characters, overlapping | 報酬 | 0.12 | 2",
            "other text, overlapping | 黙ってて | 0.12 | 2",
        ],
    )
    fun `a region another overlapping region already holds goes`(
        case: String,
        original: String,
        top: Float,
        count: Int,
    ) {
        val outer = PageRegion(PageBox(0.1f, 0.1f, 0.4f, 0.3f), "私の家も/報酬は", "Mine", letterBox = null)
        val other = PageRegion(PageBox(0.15f, top, 0.35f, top + 0.1f), original, "It", letterBox = null)

        MissedText.withoutRepeated(listOf(outer, other), 1000, 1500).size shouldBe count
    }

    @ParameterizedTest(name = "a box over the line reading {0}: {1} block left")
    @CsvSource("'', 1", "!!, 1", "字, 0", "Hola, 0")
    fun `a box with no original read hides no text from the missed-text pass`(original: String, blocks: Int) {
        val lines = listOf(Box(400, 300, 430, 420))
        val box = PageRegion(PageBox(0.39f, 0.19f, 0.44f, 0.29f), original, "!!", letterBox = null)

        MissedText.find(lines, listOf(box), 1000, 1500).blocks.size shouldBe blocks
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
