package reikai.translate.page.letter

import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class DrawnStyleTest {

    private val width = 40
    private val height = 40

    // A bar of [glyph] down the middle, rimmed two pixels wide in [rim], on a [ground] page; its ink, as the detector's
    // mask does, takes in a pixel of rim each side
    private fun page(glyph: Int, rim: Int, ground: Int): Pair<IntArray, IntArray> {
        val argb = IntArray(width * height) { ground }
        val ink = mutableListOf<Int>()
        for (y in 5 until 35) {
            for (x in 16 until 24) {
                val p = y * width + x
                argb[p] = if (x in 18 until 22 && y in 7 until 33) glyph else rim
                if (x in 17 until 23 && y in 7 until 33) ink += p
            }
        }
        return argb to ink.toIntArray()
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "dark glyphs rimmed light, 281C14, F0E0D0, 808080, 281C14, true",
        "light glyphs rimmed dark, F0E0D0, 281C14, 808080, F0E0D0, false",
    )
    fun `drawn lettering's fill is its glyphs' colour and its rim the ring round them`(
        case: String,
        glyph: String,
        rim: String,
        ground: String,
        fill: String,
        rimLighter: Boolean,
    ) {
        val (argb, ink) = page(glyph.toInt(16), rim.toInt(16), ground.toInt(16))

        val style = DrawnStyle.of(argb, width, height, ink)

        style.fill shouldBe fill.toInt(16)
        (DrawnStyle.luminance(style.rim) > DrawnStyle.luminance(style.fill)) shouldBe rimLighter
        DrawnStyle.contrast(style.fill, style.rim) shouldBeGreaterThan DrawnStyle.MIN_CONTRAST
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "no ink, 0",
        "ink over the whole page, 1600",
    )
    fun `lettering with nothing round it to sample is set plain`(case: String, inked: Int) {
        val argb = IntArray(width * height) { 0x336699 }
        val pixels = IntArray(inked) { it }

        DrawnStyle.of(argb, width, height, pixels) shouldBe DrawnStyle.PLAIN
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "a light rim on dark art stays, 281C14, FFFFFF, 000000, FFFFFF, 281C14",
        "a dim rim on dark art turns white, 281C14, 404040, 000000, FFFFFF, 000000",
        "a pale rim on light art turns black, 281C14, C0C0C0, FFFFFF, 000000, FFFFFF",
        "a fill as pale as its kept rim turns black, EEEEEE, FFFFFF, 000000, FFFFFF, 000000",
    )
    fun `a note's rim always stands out from the art it sits on, and its fill from its rim`(
        case: String,
        fill: String,
        rim: String,
        ground: String,
        readableRim: String,
        readableFill: String,
    ) {
        val style = DrawnStyle(fill = fill.toInt(16), rim = rim.toInt(16), glow = rim.toInt(16))

        val readable = style.readableOn(ground.toInt(16))

        readable.rim shouldBe readableRim.toInt(16)
        readable.fill shouldBe readableFill.toInt(16)
    }
}
