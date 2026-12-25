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
import kotlin.random.Random

/** Each operation against OpenCV's own answer on the same image (`scripts/page_image_fixtures.py`). */
class ShapeOpsTest {

    private val fixture = Json.parseToJsonElement(
        javaClass.getResource("/page-image/morphology.json")!!.readText(),
    ) as JsonObject
    private val width = fixture.getValue("width").jsonPrimitive.int
    private val height = fixture.getValue("height").jsonPrimitive.int
    private val mask = Mask.page(width, height, ints("mask").map { it != 0 }.toBooleanArray())
    private val gray = ints("gray").toIntArray()

    private fun ints(key: String) = fixture.getValue(key).jsonArray.map { it.jsonPrimitive.int }

    private fun floats(key: String) = fixture.getValue(key).jsonArray.map { it.jsonPrimitive.float }

    /** The pixels where [actual] differs from OpenCV's [key], as "x,y" for a readable failure. */
    private fun differences(actual: BooleanArray, key: String) =
        ints(key).withIndex().filter { (i, v) ->
            (v != 0) != actual[i]
        }.map { "${it.index % width},${it.index / width}" }

    @ParameterizedTest(name = "mask size {0}")
    @CsvSource("3, dist3", "5, dist5")
    fun `the distance map matches OpenCV's chamfer distances`(size: Int, key: String) {
        val distances = ShapeOps.distance(mask, size)
        val distance = FloatArray(width * height) { distances[it] }

        // Exact: a tie the erase breaks by the first maximum turns on the last bit
        floats(key).withIndex().filter { (i, v) -> v != distance[i] }
            .map { (i, v) -> "$i: $v vs ${distance[i]}" }.take(5) shouldBe emptyList()
    }

    @ParameterizedTest(name = "eight {0}")
    @CsvSource("true, labels8", "false, labels4")
    fun `parts are numbered as OpenCV numbers them`(eight: Boolean, key: String) {
        val speck = ints("speck").map { it != 0 }.toBooleanArray()

        val parts = MaskOps.components(Mask.page(width, height, speck), eight)
        val labels = IntArray(width * height) { parts.label(it) }

        ints(key).withIndex().filter { (i, v) -> v != labels[i] }
            .map { (i, v) -> "${i % width},${i / width}: $v vs ${labels[i]}" }.take(5) shouldBe emptyList()
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource("erode7", "dilateEllipse7", "closeEllipse15", "closeEllipse41", "filled")
    fun `each shape operation marks the pixels OpenCV marks`(key: String) {
        val actual = when (key) {
            "erode7" -> ShapeOps.erode(mask, 7)
            "dilateEllipse7" -> ShapeOps.dilateEllipse(mask, 7)
            "closeEllipse15" -> ShapeOps.closeEllipse(mask, 15)
            "closeEllipse41" -> ShapeOps.closeEllipse(mask, 41)
            else -> ShapeOps.fillHoles(mask)
        }.toPage()

        differences(actual, key) shouldBe emptyList()
    }

    @ParameterizedTest(name = "size {0}")
    @CsvSource("5, median5", "31, median31")
    fun `the median blur matches OpenCV's`(size: Int, key: String) {
        ShapeOps.median(gray, width, height, size).toList() shouldBe ints(key)
    }

    @ParameterizedTest(name = "{0} wide on a {1} x {2} page")
    @CsvSource("3, 5, 4", "4, 6, 5", "5, 3, 2", "8, 9, 13", "31, 40, 33")
    fun `the running median is each window's middle value, the edge repeated outward`(k: Int, w: Int, h: Int) {
        val random = Random(k * 1000 + w * 10 + h)
        // Runs of one level among the noise, so the median also has to stay put and jump far
        val page = IntArray(w * h) { if (random.nextInt(3) == 0) 200 else random.nextInt(256) }
        val r = k / 2
        val sorted = IntArray(w * h) { p ->
            val window = (-r..r).flatMap { dy ->
                (-r..r).map { dx ->
                    page[(p / w + dy).coerceIn(0, h - 1) * w + (p % w + dx).coerceIn(0, w - 1)]
                }
            }.sorted()
            window[k * k / 2]
        }

        ShapeOps.median(page, w, h, k).toList() shouldBe sorted.toList()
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
