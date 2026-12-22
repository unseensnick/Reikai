package reikai.translate.page

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.page.image.Raster
import kotlin.math.roundToInt

class StripTilesTest {

    // Ink on every row (alternate pixels black and white), but for white gutters at [gutters]
    private fun strip(width: Int, height: Int, gutters: List<IntRange> = emptyList()) =
        Raster(
            width,
            height,
            IntArray(width * height) { at ->
                val row = at / width
                if (gutters.any { row in it } || at % 2 == 0) WHITE else BLACK
            },
        )

    @ParameterizedTest(name = "{0} x {1} is one tile")
    @CsvSource("100, 100", "100, 200", "300, 100")
    fun `a page no taller than two widths is one tile, itself`(width: Int, height: Int) {
        StripTiles.rows(strip(width, height)) shouldBe listOf(0 until height)
    }

    @Test
    fun `a strip is cut in the middle of its gutter`() {
        val rows = StripTiles.rows(strip(100, 300, gutters = listOf(170..189)))

        rows.first() shouldBe (0 until 179)
    }

    @Test
    fun `tiles cover every row of a strip once, each between one and two widths tall`() {
        val rows = StripTiles.rows(strip(100, 1234, gutters = listOf(140..159, 600..610, 1229..1233)))

        rows.flatMap { it.toList() } shouldBe (0 until 1234).toList()
        rows.all { it.count() in 100..200 } shouldBe true
    }

    // A reader that shrinks an image taller than its side reads each window at full size; one as wide as its side is
    // shrunk whatever its tiles, so is cut as for any reader
    @ParameterizedTest(name = "{0} wide, side {1}")
    @CsvSource("100, 300", "250, 300", "400, 300")
    fun `a strip cut for a reader's side gives windows no taller than it, covering every row once`(
        width: Int,
        side: Int,
    ) {
        val page = strip(width, 3000)

        val rows = StripTiles.rows(page, side)

        rows.flatMap { it.toList() } shouldBe (0 until 3000).toList()
        rows.all { StripTiles.readRows(it, width, 3000).count() <= side } shouldBe (width < side)
    }

    @Test
    fun `a gutter at the very bottom leaves no sliver of a tile`() {
        val rows = StripTiles.rows(strip(100, 201, gutters = listOf(196..200)))

        (rows.last().count() >= 100) shouldBe true
    }

    @Test
    fun `tiles read over their overlap join into one read, a region in the overlap kept once`() {
        val tiles = listOf(0 until 200, 200 until 400)
        // Read over rows 0..224 and 175..399; the one at rows 190..210 is in both reads, the one at 180..230 only the
        // second, whose top is above the cut and middle below it
        val reads = listOf(
            PageRead(listOf(region(100, 150, over = 0..224), region(190, 210, over = 0..224)), core(225, 5)),
            PageRead(
                listOf(
                    region(190, 210, over = 175..399),
                    region(180, 230, over = 175..399),
                    region(
                        250,
                        300,
                        over =
                        175..399,
                    ),
                ),
                core(225, 60 * 100),
            ),
        )

        val page = StripTiles.joined(reads, tiles, 100, 400)

        page.regions.map { pixelRows(it) } shouldBe listOf(100..150, 190..210, 180..230, 250..300)
        page.core.indices.filter { page.core[it] } shouldBe listOf(5, (175 + 60) * 100)
    }

    @Test
    fun `a strip is cut clear of its lettering where the page allows, each region drawn in one tile`() {
        val across = region(175, 225, over = 0..399)

        val tiles = StripTiles.split(
            strip(100, 400, gutters = listOf(200..250)),
            listOf(across),
            BooleanArray(100 * 400),
        )

        tiles.none { tile -> tile.rows.first in 176..225 } shouldBe true
        tiles.sumOf { it.regions.size } shouldBe 1
    }

    @Test
    fun `a region is drawn in its tile's own rows`() {
        val tiles = StripTiles.split(
            strip(100, 400, gutters = listOf(200..250)),
            listOf(region(250, 300, over = 0..399)),
            BooleanArray(100 * 400),
        )

        tiles.map { tile -> tile.regions.map { pixelRows(it, tile.rows.count()) } } shouldBe
            listOf(emptyList(), listOf(50..100))
    }

    // A region over page rows [top] to [bottom], as fractions of the read rows [over]
    private fun region(top: Int, bottom: Int, over: IntRange): PageRegion {
        val y = { row: Int -> (row - over.first).toFloat() / over.count() }
        return PageRegion(
            PageBox(0.1f, y(top), 0.9f, y(bottom)),
            "原文",
            "English",
            PageBox(0.2f, y(top), 0.8f, y(bottom)),
        )
    }

    private fun pixelRows(region: PageRegion, height: Int = 400) =
        (region.box.top * height).roundToInt()..(region.box.bottom * height).roundToInt()

    private fun core(rows: Int, set: Int) = BooleanArray(100 * rows) { it == set }

    private companion object {
        const val WHITE = 0xFFFFFFFF.toInt()
        const val BLACK = 0xFF000000.toInt()
    }
}
