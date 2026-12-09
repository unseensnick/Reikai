package reikai.translate.page.image

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import kotlin.math.abs

/** Each operation against OpenCV's own answer on the same image (`scripts/page_image_fixtures.py`). */
class ShapeOpsTest {

    private val fixture = Json.parseToJsonElement(
        javaClass.getResource("/page-image/morphology.json")!!.readText(),
    ) as JsonObject
    private val width = fixture.getValue("width").jsonPrimitive.int
    private val height = fixture.getValue("height").jsonPrimitive.int
    private val mask = ints("mask").map { it != 0 }.toBooleanArray()
    private val gray = ints("gray").toIntArray()

    private fun ints(key: String) = fixture.getValue(key).jsonArray.map { it.jsonPrimitive.int }

    private fun floats(key: String) = fixture.getValue(key).jsonArray.map { it.jsonPrimitive.float }

    /** The pixels where [actual] differs from OpenCV's [key], as "x,y" for a readable failure. */
    private fun differences(actual: BooleanArray, key: String) =
        ints(key).withIndex().filter { (i, v) ->
            (v != 0) != actual[i]
        }.map { "${it.index % width},${it.index / width}" }

    @ParameterizedTest(name = "mask size {0}")
    @CsvSource("3, dist3, 1e-6", "5, dist5, 0")
    fun `the distance map matches OpenCV's chamfer distances`(size: Int, key: String, slack: Float) {
        val distance = ShapeOps.distance(mask, width, height, size)

        // A tie the erase breaks by the first maximum turns on the last bit. IPP's closed 3x3 lands a float step away
        floats(key).withIndex().filter { (i, v) -> abs(v - distance[i]) > slack }
            .map { (i, v) -> "$i: $v vs ${distance[i]}" }.take(5) shouldBe emptyList()
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource("erode7", "dilateEllipse7", "closeEllipse15", "closeEllipse41", "filled")
    fun `each shape operation marks the pixels OpenCV marks`(key: String) {
        val actual = when (key) {
            "erode7" -> ShapeOps.erode(mask, width, height, 7)
            "dilateEllipse7" -> ShapeOps.dilateEllipse(mask, width, height, 7)
            "closeEllipse15" -> ShapeOps.closeEllipse(mask, width, height, 15)
            "closeEllipse41" -> ShapeOps.closeEllipse(mask, width, height, 41)
            else -> ShapeOps.fillHoles(mask, width, height)
        }

        differences(actual, key) shouldBe emptyList()
    }

    @ParameterizedTest(name = "size {0}")
    @CsvSource("5, median5", "31, median31")
    fun `the median blur matches OpenCV's`(size: Int, key: String) {
        ShapeOps.median(gray, width, height, size).toList() shouldBe ints(key)
    }

    @Test
    fun `a percentile interpolates as NumPy's does`() {
        val corner = IntArray(7 * 9) { gray[(it / 9) * width + it % 9] }

        ShapeOps.percentile(gray, 90.0) shouldBe
            (fixture.getValue("percentile90").jsonPrimitive.double plusOrMinus 1e-9)
        ShapeOps.percentile(corner, 37.0) shouldBe
            (fixture.getValue("percentile37").jsonPrimitive.double plusOrMinus 1e-9)
    }
}
