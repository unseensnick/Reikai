package reikai.translate.page.image

import io.kotest.matchers.floats.shouldBeLessThan
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import kotlin.math.abs

/** The fill's operations against OpenCV's own answers on a drawn colour page (`scripts/page_image_fixtures.py`). */
class FillOpsTest {

    private val fixture = Json.parseToJsonElement(
        javaClass.getResource("/page-image/fill.json")!!.readText(),
    ) as JsonObject
    private val width = fixture.getValue("width").jsonPrimitive.int
    private val height = fixture.getValue("height").jsonPrimitive.int
    private val colour = ints("colour")

    private fun ints(key: String, from: JsonObject = fixture) = from.getValue(key).jsonArray.map {
        it.jsonPrimitive.int
    }

    /** The colour page's channel [c] (OpenCV's order), cut to its top-left [w] by [h]. */
    private fun plane(c: Int, w: Int = width, h: Int = height) = IntArray(w * h) {
        colour[
            ((it / w) * width + it % w) *
                3 +
                c,
        ]
    }

    @Test
    fun `classic inpainting fills the holes with OpenCV's values`() {
        val hole = ints("hole").map { it != 0 }.toBooleanArray()
        val planes = Array(3) { plane(it) }

        Inpaint.telea(planes, hole, width, height, 3)

        val want = ints("telea")
        val differ = (0 until width * height * 3).count { planes[it % 3][it / 3] != want[it] }
        differ shouldBe 0
    }

    @Test
    fun `a page's grey levels are OpenCV's`() {
        val raster = Raster(
            width,
            height,
            IntArray(width * height) {
                0xFF shl 24 or (plane(2)[it] shl 16) or
                    (plane(1)[it] shl 8) or
                    plane(0)[it]
            },
        )

        raster.gray().toList() shouldBe ints("gray")
    }

    @ParameterizedTest(name = "sigma {0}")
    @CsvSource("25, blur25", "4, blur4")
    fun `the Gaussian blur matches OpenCV's to float rounding`(sigma: Double, key: String) {
        val plane = fixture.getValue("plane").jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
        // The bottom-right part only, so the region's offsets and the reflected edges are both exercised
        val region = Box(30, 20, width, height)

        val blurred = Smooth.gaussian(plane, width, height, sigma, region)

        val want = fixture.getValue(key).jsonArray.map { it.jsonPrimitive.float }
        val worst = (0 until region.area).maxOf { i ->
            val x = region.left + i % region.width
            val y = region.top + i / region.width
            abs(blurred[i] - want[y * width + x])
        }
        worst shouldBeLessThan 2e-3f
    }

    @ParameterizedTest(name = "case {0}")
    @ValueSource(ints = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11])
    fun `each resize gives OpenCV's pixels`(case: Int) {
        val o = fixture.getValue("resizes").jsonArray[case].jsonObject
        val (w, h) = ints("from", o)
        val (tw, th) = ints("to", o)
        val want = ints("out", o)

        val got = when (o.getValue("how").jsonPrimitive.content) {
            "area" -> Array(3) { resizeArea(plane(it, w, h), w, h, tw, th) }
            "cubic" -> resizeCubic(Array(3) { plane(it, w, h) }, w, h, tw, th)
            // A mask's pick, read back through the channel values it picked
            else -> Array(3) { c ->
                val picked = MaskOps.resizeNearest(BooleanArray(w * h) { plane(c, w, h)[it] >= 128 }, w, h, tw, th)
                IntArray(tw * th) { if (picked[it]) 1 else 0 }
            }
        }

        val nearest = o.getValue("how").jsonPrimitive.content == "nearest"
        val differ = (0 until tw * th * 3).count {
            val v = got[it % 3][it / 3]
            if (nearest) v != (if (want[it] >= 128) 1 else 0) else v != want[it]
        }
        differ shouldBe 0
    }
}
