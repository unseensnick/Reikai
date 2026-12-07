package reikai.translate.page.image

import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** Panel borders found as OpenCV finds them on the same page (`scripts/page_image_fixtures.py`). */
class LinesTest {

    private val fixture = Json.parseToJsonElement(
        javaClass.getResource("/page-image/lines.json")!!.readText(),
    ) as JsonObject
    private val width = fixture.getValue("width").jsonPrimitive.int
    private val height = fixture.getValue("height").jsonPrimitive.int

    private fun ints(key: String) = fixture.getValue(key).jsonArray.map { it.jsonPrimitive.int }.toIntArray()

    private fun mask(key: String) = fixture.getValue(key).jsonArray.map { it.jsonPrimitive.int != 0 }.toBooleanArray()

    private val segments = fixture.getValue("segments").jsonArray.map { s ->
        s.jsonArray.map { it.jsonPrimitive.int }.let { Segment(it[0], it[1], it[2], it[3]) }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource("the dark ink as 0 and 255, dark, edges", "a grey page, panel, panelEdges")
    fun `the edges are the pixels OpenCV's Canny marks`(case: String, image: String, expected: String) {
        val edges = Lines.edges(ints(image), width, height)

        edges.toList() shouldBe mask(expected).toList()
    }

    @Test
    fun `the segments are HoughLinesP's, in its order`() {
        Lines.segments(mask("edges"), width, height, threshold = 60, minLength = 80, maxGap = 4) shouldBe segments
    }

    @Test
    fun `a segment drawn wide covers what OpenCV's thick line covers, to within its edge pixels (98% of them)`() {
        val drawn = BooleanArray(width * height)
        segments.forEach { Lines.draw(drawn, width, height, it, thickness = 5) }
        val theirs = mask("thick")

        val both = drawn.indices.count { drawn[it] && theirs[it] }
        val either = drawn.indices.count { drawn[it] || theirs[it] }

        both.toDouble() / either shouldBeGreaterThan 0.97
    }
}
