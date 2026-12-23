package reikai.translate.page.fill

import io.kotest.matchers.ranges.shouldBeIn
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.page.image.Raster
import kotlin.math.hypot

/**
 * What goes to the slow model and what does not, on drawn pages. The fill's rules one by one are checked against the
 * spike's own fill on real pages (`PageFillParityTest`).
 */
class PageFillTest {

    private val size = 400

    private fun page(shade: (x: Int, y: Int) -> Int) = Raster(
        size,
        size,
        IntArray(size * size) {
            val v = shade(it % size, it / size)
            0xFF shl 24 or (v shl 16) or (v shl 8) or v
        },
    )

    private fun mask(set: (x: Int, y: Int) -> Boolean) = BooleanArray(size * size) { set(it % size, it / size) }

    private class Asked : Inpainter {
        val sizes = mutableListOf<Pair<Int, Int>>()
        override fun fill(planes: Array<IntArray>, hole: BooleanArray, width: Int, height: Int): Array<IntArray> {
            sizes += width to height
            return Array(3) { IntArray(width * height) { 77 } }
        }
    }

    @Test
    fun `erased lettering on a bubble's paper is filled from that paper, without the model`() {
        // Too dark for the plain-paper fill, so only the bubble's own paper keeps it from the model
        val paper = 150
        val disk = { x: Int, y: Int -> hypot(x - 200.0, y - 200.0) < 120 }
        val text = { x: Int, y: Int -> x in 180 until 220 && y in 185 until 215 }
        val asked = Asked()

        val filled = PageFill(asked).run(
            page { x, y -> if (text(x, y)) 20 else paper },
            mask(text),
            IntArray(size * size) { if (disk(it % size, it / size)) 1 else 0 },
            emptyMap(),
        )

        asked.sizes shouldBe emptyList()
        // The blend cuts its real value down to a whole one, as the spike's does
        (filled.argb[200 * size + 200] and 0xFF) shouldBeIn paper - 1..paper
    }

    @Test
    fun `lettering on art goes to the model on one patch fitted to it, its answer written into the hole only`() {
        val text = { x: Int, y: Int -> x in 180 until 220 && y in 185 until 215 }
        val asked = Asked()

        val filled = PageFill(asked).run(
            page { x, y ->
                (x * 7 + y * 13) % 200
            },
            mask(text),
            IntArray(size * size),
            emptyMap(),
        )

        // 40 x 30 of holes grown by 4 a side with 96 px of drawing round them, in steps of 32: 256 square, read so
        asked.sizes shouldBe listOf(256 to 256)
        (filled.argb[200 * size + 200] and 0xFF) shouldBe 77
        (filled.argb[100 * size + 100] and 0xFF) shouldBe (100 * 7 + 100 * 13) % 200
    }

    @ParameterizedTest(name = "paper at {0}: model asked {1} times, filled with {2}")
    @CsvSource("200, 0, 200", "150, 1, 77")
    fun `a hole on light plain paper outside any bubble is filled from that paper, on darker paper by the model`(
        shade: Int,
        asks: Int,
        filledWith: Int,
    ) {
        val text = { x: Int, y: Int -> x in 180 until 220 && y in 185 until 215 }
        val asked = Asked()

        val filled = PageFill(asked).run(
            page { x, y ->
                if (text(x, y)) 20 else shade
            },
            mask(text),
            IntArray(size * size),
            emptyMap(),
        )

        asked.sizes.size shouldBe asks
        (filled.argb[200 * size + 200] and 0xFF) shouldBe filledWith
    }

    @Test
    fun `a hole too tall for one patch on a page narrower than a patch is read at full patch size, not refused`() {
        val w = 300
        val h = 600
        val asked = Asked()
        val page = Raster(
            w,
            h,
            IntArray(w * h) {
                val v =
                    (it % w * 7 + it / w * 13) % 200
                0xFF shl 24 or (v shl 16) or (v shl 8) or v
            },
        )
        val text = BooleanArray(w * h) { it % w in 130 until 170 && it / w in 50 until 550 }

        PageFill(asked).run(page, text, IntArray(w * h), emptyMap())

        asked.sizes shouldBe listOf(512 to 512)
    }

    @ParameterizedTest(name = "marked wiped by the erase: {0}")
    @CsvSource("true, 0", "false, 1")
    fun `a bubble wiped edge to edge is filled from its own paper between the glyphs, else by the model`(
        wiped: Boolean,
        asks: Int,
    ) {
        // Paper too dark for the plain-paper fill, striped with glyphs, erased up to a pixel short of its shape's edge,
        // so no untouched paper is in the blend's reach
        val paper = 150
        val disk = { x: Int, y: Int -> hypot(x - 200.0, y - 200.0) < 60 }
        val hole = { x: Int, y: Int -> hypot(x - 200.0, y - 200.0) < 56 }
        val asked = Asked()

        val filled = PageFill(asked).run(
            page { x, y -> if (hole(x, y) && x % 8 < 3) 20 else paper },
            mask(hole),
            IntArray(size * size) { if (disk(it % size, it / size)) 1 else 0 },
            if (wiped) mapOf(1 to paper) else emptyMap(),
        )

        asked.sizes.size shouldBe asks
        (filled.argb[200 * size + 200] and 0xFF) shouldBeIn if (wiped) paper - 1..paper else 77..77
    }

    @Test
    fun `two touching bubbles wiped edge to edge are each filled from their own paper`() {
        // Two halves of one disk, labelled apart, their papers 150 and 120, erased as one hole across the seam
        val disk = { x: Int, y: Int -> hypot(x - 200.0, y - 200.0) < 60 }
        val hole = { x: Int, y: Int -> hypot(x - 200.0, y - 200.0) < 56 }
        val paper = { x: Int -> if (x < 200) 150 else 120 }
        val asked = Asked()

        val filled = PageFill(asked).run(
            page { x, y -> if (hole(x, y) && x % 8 < 3) 20 else paper(x) },
            mask(hole),
            IntArray(size * size) { if (disk(it % size, it / size)) (if (it % size < 200) 1 else 2) else 0 },
            mapOf(1 to 150, 2 to 120),
        )

        asked.sizes shouldBe emptyList()
        (filled.argb[200 * size + 170] and 0xFF) shouldBeIn 149..150
        (filled.argb[200 * size + 230] and 0xFF) shouldBeIn 119..120
    }
}
