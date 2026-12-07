package reikai.translate.page.image

import io.kotest.matchers.floats.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import kotlin.math.abs

/** Expected values are Pillow's BILINEAR (antialiased) and OpenCV's INTER_LINEAR on the same row. */
class ResampleTest {

    @ParameterizedTest(name = "antialias {0}, to {1}")
    @CsvSource(
        delimiter = '|',
        value = [
            "true  | 3  | 55,187,95",
            "false | 3  | 0,255,73",
            "true  | 10 | 0,0,64,242,255,197,86,30,96,200",
            "false | 10 | 0,0,64,242,255,197,86,30,96,200",
        ],
    )
    fun `a row scales as the library each model was trained with scales it`(
        antialias: Boolean,
        to: Int,
        expected: String,
    ) {
        val row = intArrayOf(0, 0, 255, 255, 90, 10, 200)

        val want = expected.split(',').map { it.trim().toInt() }

        val scaled = resample(row, 7, 1, to, 1, antialias)

        // Each library rounds by its own fixed-point weights, so a value on a half can land either side
        val worst = scaled.toList().zip(want).maxOf { (a, e) -> abs(a - e) }
        worst shouldBeLessThanOrEqual 1
    }

    @ParameterizedTest(name = "to {0}")
    @CsvSource("up, 37, 29", "down, 7, 5")
    fun `logits scale as OpenCV's INTER_LINEAR scales a float plane`(key: String, toWidth: Int, toHeight: Int) {
        val fixture = Json.parseToJsonElement(
            javaClass.getResource("/page-image/resize.json")!!.readText(),
        ) as JsonObject
        fun floats(name: String) = fixture.getValue(name).jsonArray.map { it.jsonPrimitive.float }
        val logits = floats("logits").toFloatArray()

        val scaled = resample(logits, 16, 12, toWidth, toHeight)

        floats(key).withIndex().maxOf { (i, v) -> abs(v - scaled[i]) } shouldBeLessThan 1e-3f
    }
}
