package reikai.translate.page

import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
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
    fun `a seam's patch is only what its draw changed, clear elsewhere`() {
        val band = Raster(10, 10, IntArray(100) { WHITE })
        // One pixel lettered at (5, 5)
        val drawn = band.argb.copyOf().also { it[5 * 10 + 5] = INK }

        val patch = Seams.patch(drawn, band)

        (0 until 100).filter { patch[it] != 0 } shouldBe listOf(5 * 10 + 5)
        patch[5 * 10 + 5] shouldBe INK
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "the region across the seam at its foot, 0.2, 0.9, 1.1, true, false",
        "its half the page read alone, 0.25, 0.94, 0.99, true, false",
        "a region mid page, 0.1, 0.3, 0.5, true, true",
        "a region at the foot the crossing one misses, 0.7, 0.94, 0.99, true, true",
        "a half at a foot with no seam there, 0.25, 0.94, 0.99, false, true",
    )
    fun `a page draws itself all but its seams' regions and the halves of them it read`(
        case: String,
        left: Float,
        top: Float,
        bottom: Float,
        seamAtFoot: Boolean,
        drawn: Boolean,
    ) {
        val crossing = PageRegion(PageBox(0.2f, 0.9f, 0.6f, 1.1f), "그건 자네", "", letterBox = null)
        val candidate = PageRegion(PageBox(left, top, left + 0.2f, bottom), "그건", "", letterBox = null)

        val own = Seams.own(listOf(crossing, candidate), listOf(seamAtFoot))

        (candidate in own) shouldBe drawn
    }

    // Its own answer was paid for, and the seam may never get one
    @Test
    fun `a page draws the half it read of a bubble across a seam nothing could read`() {
        val half = PageRegion(PageBox(0.25f, 0.94f, 0.45f, 1f), "그건", "That", letterBox = null)
        val seam = Seams.onPage(Seams.unread(1380, 690), 1380, 690, 1600, above = true)

        (half in Seams.own(listOf(seam, half), listOf(true))) shouldBe true
        (half in Seams.own(listOf(seam.copy(unread = false), half), listOf(true))) shouldBe false
        (half in Seams.own(listOf(seam.copy(unread = false, foundEmpty = true), half), listOf(true))) shouldBe true
    }

    @Test
    fun `an empty spot across a seam counts once, on the page above`() {
        fun spot(top: Float, bottom: Float) =
            PageRegion(PageBox(0.2f, top, 0.6f, bottom), "口", "", letterBox = null, foundEmpty = true)
        val half = spot(0.94f, 1f)
        val halfBelow = spot(0f, 0.06f)

        Seams.spots(listOf(spot(0.4f, 0.5f), spot(0.9f, 1.1f), half)) shouldBe 2
        Seams.spots(listOf(spot(-0.1f, 0.1f), halfBelow)) shouldBe 0
        // Read by its page alone, with no seam to count it
        Seams.spots(listOf(half, halfBelow, spot(0.9f, 1.1f).copy(foundEmpty = false))) shouldBe 2
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "past the foot at the seam below, 0.9, 1.1, true, true",
        "past the foot at the seam above, 0.9, 1.1, false, false",
        "past the top at the seam above, -0.1, 0.1, false, true",
        "past the top at the seam below, -0.1, 0.1, true, false",
    )
    fun `a crossing region is the seam's it runs past the page's edge at`(
        case: String,
        top: Float,
        bottom: Float,
        atFoot: Boolean,
        at: Boolean,
    ) {
        Seams.isAt(region(top, bottom), atFoot) shouldBe at
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "a slice above its seam, 1600, 1380, true, 0, 689, 910, 1599",
        "a slice below its seam, 1600, 1380, false, 690, 1379, 0, 689",
        "a short page above, 500, 1190, true, 0, 499, 0, 499",
        "a short page below, 500, 1190, false, 690, 1189, 0, 499",
    )
    fun `a page lays over itself only its own rows of its seam's patch`(
        case: String,
        height: Int,
        patchHeight: Int,
        atFoot: Boolean,
        srcFirst: Int,
        srcLast: Int,
        dstFirst: Int,
        dstLast: Int,
    ) {
        val (src, dst) = Seams.rowsOf(690, height, patchHeight, atFoot)

        src shouldBe srcFirst..srcLast
        dst shouldBe dstFirst..dstLast
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "a page alone, , , ''",
        "a slice of another width below, , 720, ''",
        "a slice below, , 690, -6",
        "a slice above, 690, , -5",
        "slices both sides, 690, 690, -5 -6",
    )
    fun `a page has a seam with each slice of its strip beside it`(
        case: String,
        aboveWidth: Int?,
        belowWidth: Int?,
        seams: String,
    ) {
        val part = partOf(5, "page", slice(aboveWidth, "above"), slice(belowWidth, "below"))

        part.seams.joinToString(" ") { it.index.toString() } shouldBe seams
        (part.key == MangaPageTranslator.keyOf("page", DECISION)) shouldBe seams.isEmpty()
    }

    @Test
    fun `both pages of a seam name it alike`() {
        val upper = partOf(5, "upper", null, slice(690, "lower")).seams.single()
        val lower = partOf(6, "lower", slice(690, "upper"), null).seams.single()

        lower.index shouldBe upper.index
        lower.key shouldBe upper.key
        lower.record shouldBe upper.record
    }

    @Test
    fun `a page is named anew when the slice beside it changes`() {
        val before = partOf(5, "page", null, slice(690, "lower"))
        val after = partOf(5, "page", null, slice(690, "lower, edited"))

        after.key shouldNotBe before.key
        after.record shouldNotBe before.record
    }

    private fun slice(width: Int?, hash: String) = width?.let { Slice(hash, it to 1600, READ) }

    private fun partOf(index: Int, hash: String, above: Slice?, below: Slice?) =
        MangaPageTranslator.partOf(DECISION, READ_DECISION, index, Slice(hash, 690 to 1600, READ), above, below)

    private fun region(top: Float, bottom: Float) = PageRegion(
        PageBox(0.1f, top, 0.9f, bottom),
        "x",
        "y",
        letterBox = null,
    )

    private companion object {
        const val WHITE = -0x1
        const val INK = -0x1000000
        const val DECISION = "draw"
        const val READ_DECISION = "read"
        val READ: suspend () -> ByteArray = { ByteArray(0) }
    }
}
