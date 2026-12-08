package reikai.translate.page.free

import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Test
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import kotlin.math.abs

class TextRecogniserTest {

    /** The spike's input on a page drawn by `scripts/reading_vote_fixtures.py`: a row, then a column. */
    private val fixture = Json.parseToJsonElement(
        javaClass.getResource("/reading-vote/recogniser-inputs.json")!!.readText(),
    ) as JsonObject

    @Test
    fun `a line goes in as OpenCV made it, within a grey level`() {
        val page = Raster(
            fixture.getValue("width").jsonPrimitive.int,
            fixture.getValue("height").jsonPrimitive.int,
            fixture.getValue("argb").jsonArray.map { it.jsonPrimitive.long.toInt() }.toIntArray(),
        )

        val off = fixture.getValue("lines").jsonArray.map { it.jsonObject }.map { line ->
            val (l, t, r, b) = line.getValue("line").jsonArray.map { it.jsonPrimitive.int }
            val expected = line.getValue("planes").jsonArray.map { it.jsonPrimitive.float }
            val (planes, width) = TextRecogniser.input(page, Box(l, t, r, b))
            // One grey level is 2 / 255 on the -1..1 scale
            width to (planes.size == expected.size && planes.indices.all { abs(planes[it] - expected[it]) <= 0.0081f })
        }

        off shouldBe
            fixture.getValue("lines").jsonArray.map { it.jsonObject.getValue("width").jsonPrimitive.int to true }
    }

    @Test
    fun `a run of one class reads once, and the blank and the class past the characters are a gap and a space`() {
        // Steps: blank, A, A, blank, A, B, space, B
        val classes = 4
        val best = listOf(0, 1, 1, 0, 1, 2, 3, 2)
        val scores = FloatArray(best.size * classes).also { s ->
            best.forEachIndexed { t, k -> s[t * classes + k] = 1f }
        }

        TextRecogniser.decode(scores, best.size, classes, listOf("A", "B")) shouldBe "AAB B"
    }

    @Test
    fun `upright lines read right to left, lying ones top to bottom`() {
        val columns = listOf(Box(10, 0, 20, 60), Box(40, 0, 50, 60))
        val rows = listOf(Box(0, 40, 60, 50), Box(0, 10, 60, 20))

        (TextRecogniser.inReadingOrder(columns) to TextRecogniser.inReadingOrder(rows)) shouldBe
            (columns.reversed() to rows.reversed())
    }
}
