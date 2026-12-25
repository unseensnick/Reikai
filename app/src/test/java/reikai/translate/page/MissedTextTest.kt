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
        "on its text, '', 290, 320, true, true",
        "drifted above its text by under a glyph, '', 250, 280, true, true",
        "drifted a glyph above its text, '', 240, 270, true, true",
        "a glyph and a fifth above its text, '', 234, 264, true, false",
        "over bare art, '', 150, 200, true, false",
        "over bare art with an original, ドン, 150, 200, true, true",
        "over bare art in long vowel marks, ーー!, 150, 200, true, true",
        "over bare art in middle dots, ・・・, 150, 200, true, true",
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

        // Cut at the region's right edge (x 360, the block grown a glyph past it), not run back to x 200 under the bubble
        val note = blocks.single { 280 in it.top until it.bottom && 400 in it.left until it.right }
        (note.left > 300) shouldBe true
    }

    // Japanese and Chinese lines run together; a Korean line is a word on, so a space goes before it
    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(
        "おは/よう, おはよう",
        "大/家, 大家",
        "안녕/하세요, 안녕 하세요",
        "안녕!/하세요, 안녕! 하세요",
        "' 안녕 /  /하세요 ', 안녕 하세요",
        "ダメ/하, ダメ하",
    )
    fun `lines read apart are joined as their script is written`(lines: String, joined: String) {
        MissedText.oneLine(lines.replace('/', '\n')) shouldBe joined
    }

    // By each letter's script: a mark every script shares (the long vowel mark, the middle dot) is no original text,
    // and every form of kana, Han and Hangul is, half-width kana, compatibility jamo and ideographs past the BMP too
    @ParameterizedTest(name = "{0}: original {1}, Korean {2}")
    @CsvSource(
        "ーー!, false, false",
        "・・・, false, false",
        "ドキドキ, true, false",
        "どきどき, true, false",
        "ﾄﾞｷ, true, false",
        "轟, true, false",
        "𠮟, true, false",
        "ㅋㅋㅋ, true, true",
        "재잘, true, true",
        "Hey!, false, false",
    )
    fun `text is original by its letters' scripts`(text: String, original: Boolean, korean: Boolean) {
        (MissedText.hasOriginal(text) to MissedText.isKorean(text)) shouldBe (original to korean)
    }

    // A geometry count, not the script question: the long vowel mark and the middle dot each take a glyph's place in a
    // line. Only the blocks the recorded test pages size by count: an iteration mark, compatibility jamo, half-width
    // kana and ideographs past the BMP are original letters none of them needs counted
    @ParameterizedTest(name = "{0}: {1} glyphs")
    @CsvSource(
        "ドーン, 3", "ドーーン, 4", "ーー!, 2", "・・・, 3", "人々, 1", "𠮟る, 1", "ㅋㅋ, 0", "ｶﾞｯ, 0", "Hey!, 0",
    )
    fun `every glyph lettered in the original counts, marks no script owns included`(text: String, glyphs: Int) {
        MissedText.glyphsOf(text) shouldBe glyphs
    }

    // Lettering is what holds a glyph or an original letter, so a bubble of ㅋㅋ, counted as no glyph, is still read
    @ParameterizedTest(name = "{0}: lettering {1}")
    @CsvSource("ーー!, true", "ㅋㅋ, true", "人々, true", "ｶﾞｯ, true", "Hey!, false", "！！, false")
    fun `text is lettering by its glyphs or its original letters`(text: String, lettering: Boolean) {
        MissedText.isLettering(text) shouldBe lettering
    }

    // Lines 8 wide, so a glyph is 8: a line 8 px past the first's right edge is a glyph apart and joins, 9 px past does not
    @ParameterizedTest(name = "second line at {0}: {1} block(s)")
    @CsvSource("116, 1", "117, 2")
    fun `uncovered lines up to a glyph apart are one block`(second: Int, blocks: Int) {
        val lines = listOf(Box(100, 30, 108, 70), Box(second, 30, second + 8, 70))

        MissedText.findBeside(lines, emptyList(), 400, 200).blocks.size shouldBe blocks
    }

    // A page ends by it. A read asks whether a region was answered instead, so a stroke misread as っ still goes
    @ParameterizedTest(name = "{0} lettered {1}: left out {2}")
    @CsvSource(
        "……っ！, ……っ！, false",
        "……っ！, '', false",
        "あっ！, あっ！, true",
        "あっ！, '', true",
        "あっ！, Ah!, false",
    )
    fun `a line of sound marks is never text a page was left without`(text: String, lettering: String, out: Boolean) {
        MissedText.isLeftOut(region.copy(original = text, lettering = lettering), "en") shouldBe out
    }

    @Test
    fun `a line of sound marks never read is still left out`() {
        MissedText.isLeftOut(region.copy(original = "っ", lettering = "", unread = true), "en") shouldBe true
    }
}
