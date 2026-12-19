package reikai.translate.page

import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster

class SeamsTest {

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "two slices of one strip, 690, 1600, 690, 1600, true",
        "slices of two widths, 690, 1600, 720, 1600, false",
        "a page no strip above a slice, 690, 1000, 690, 1600, false",
        "a slice above a page no strip, 690, 1600, 690, 1000, false",
    )
    fun `two pages meet at a seam only as slices of one strip`(
        case: String,
        aboveWidth: Int,
        aboveHeight: Int,
        belowWidth: Int,
        belowHeight: Int,
        joins: Boolean,
    ) {
        Seams.joins(aboveWidth to aboveHeight, belowWidth to belowHeight) shouldBe joins
    }

    @Test
    fun `a seam's band is the page above's last width over the page below's first`() {
        // Each pixel its row and page, so the band shows which rows it took
        val above = Raster(4, 12, IntArray(48) { 1000 + it / 4 })
        val below = Raster(4, 10, IntArray(40) { 2000 + it / 4 })

        val band = Seams.band(above, below)

        band.height shouldBe 8
        (0 until band.height).map { band.argb[it * 4] } shouldBe listOf(1008, 1009, 1010, 1011, 2000, 2001, 2002, 2003)
    }

    // A band 200 tall with its line at 100; lines 10 tall set the glyph at 10
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        a line the cut runs through              | 95 105        | true
        a bubble's lines on either side, close    | 82 92, 106 116 | true
        text above it alone                       | 82 92          | false
        text both sides, far from it              | 40 50, 150 160 | false
        no text                                   | ''             | false""",
    )
    fun `a seam is read only where text lies on its line`(case: String, rows: String, read: Boolean) {
        val lines = rows.split(", ").filter { it.isNotBlank() }.map {
            val (top, bottom) = it.split(' ').map(String::toInt)
            Box(20, top, 120, bottom)
        }

        Seams.hasText(lines, 100) shouldBe read
    }

    @Test
    fun `only regions across the line are the seam's`() {
        val across = region(0.4f, 0.6f)
        val above = region(0.1f, 0.45f)
        val below = region(0.55f, 0.9f)

        Seams.crossing(listOf(above, across, below), 200, 100) shouldBe listOf(across)
    }

    // A band of 1380 rows, its line at 690, across a page of 1600 above it and one below it
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "on the page above, true, 0.94375, 1.05625",
        "on the page below, false, -0.05625, 0.05625",
    )
    fun `a crossing region lands on each page past that page's edge`(
        case: String,
        above: Boolean,
        top: Float,
        bottom: Float,
    ) {
        // Rows 600 to 780 of the band: 90 above the line, 90 below
        val crossing = region(600f / 1380, 780f / 1380)

        val placed = Seams.onPage(crossing, 1380, 690, 1600, above)

        placed.box.top shouldBe (top plusOrMinus 0.0005f)
        placed.box.bottom shouldBe (bottom plusOrMinus 0.0005f)
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "its half at the foot of the page above, 0.25, 0.94, 0.99, true, true",
        "its half at the head of the page below, 0.25, 0.01, 0.06, false, true",
        "a region short of the edge, 0.25, 0.80, 0.90, true, false",
        "a region at the edge beside it, 0.70, 0.94, 0.99, true, false",
    )
    fun `a region a page read alone is the half of a crossing one at the seam's edge`(
        case: String,
        left: Float,
        top: Float,
        bottom: Float,
        above: Boolean,
        half: Boolean,
    ) {
        val crossing = PageRegion(PageBox(0.2f, -0.1f, 0.6f, 1.1f), "그건 자네 혼자만의 생각이지.", "", letterBox = null)
        val own = PageRegion(PageBox(left, top, left + 0.2f, bottom), "그건", "", letterBox = null)

        Seams.isHalf(own, listOf(crossing), above) shouldBe half
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "the page above, true",
        "the page below, false",
    )
    fun `a crossing region placed on a page goes back onto the band as it was`(case: String, above: Boolean) {
        val crossing = region(600f / 1380, 780f / 1380)

        val back = Seams.onBand(Seams.onPage(crossing, 1380, 690, 1600, above), 1380, 690, 1600, above)

        back.box.top shouldBe (crossing.box.top plusOrMinus 0.0001f)
        back.box.bottom shouldBe (crossing.box.bottom plusOrMinus 0.0001f)
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "past the page's foot, 0.9, 1.05, true",
        "past the page's top, -0.05, 0.1, true",
        "on the page, 0.1, 0.9, false",
    )
    fun `a region placed past a page's edge is a seam's`(case: String, top: Float, bottom: Float, crossing: Boolean) {
        Seams.isCrossing(region(top, bottom)) shouldBe crossing
    }

    @Test
    fun `a seam's patch is what its draw changed and two pixels round it, clear elsewhere`() {
        val band = Raster(10, 10, IntArray(100) { WHITE })
        // One pixel lettered at (5, 5)
        val drawn = band.argb.copyOf().also { it[5 * 10 + 5] = INK }

        val patch = Seams.patch(drawn, band)

        val taken = (0 until 100).filter { patch[it] != 0 }.map { it % 10 to it / 10 }.toSet()
        taken shouldBe (3..7).flatMap { x -> (3..7).map { y -> x to y } }.toSet()
        patch[5 * 10 + 5] shouldBe INK
        patch[3 * 10 + 3] shouldBe WHITE
    }

    private fun region(top: Float, bottom: Float) = PageRegion(
        PageBox(0.1f, top, 0.9f, bottom),
        "x",
        "y",
        letterBox = null,
    )

    private companion object {
        const val WHITE = -0x1
        const val INK = -0x1000000
    }
}
