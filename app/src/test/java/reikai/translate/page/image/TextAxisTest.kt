package reikai.translate.page.image

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import kotlin.math.roundToInt
import kotlin.math.tan

class TextAxisTest {

    private val width = 200

    private fun ink(shape: String): IntArray = buildList {
        when (shape) {
            "column" -> for (y in 0 until 100) for (x in 10 until 15) add(y * width + x)
            "column leaning right" -> for (y in 0 until 100) {
                val x0 = 10 + (y * tan(Math.toRadians(10.0))).roundToInt()
                for (x in x0 until x0 + 5) add(y * width + x)
            }
            "column leaning left" -> for (y in 0 until 100) {
                val x0 = 40 - (y * tan(Math.toRadians(10.0))).roundToInt()
                for (x in x0 until x0 + 5) add(y * width + x)
            }
            "line" -> for (y in 10 until 15) for (x in 0 until 100) add(y * width + x)
            // Skewed a little, so its spread leans, though too little for a direction
            "blob" -> for (y in 0 until 20) for (x in y / 4 until y / 4 + 20) add(y * width + x)
        }
    }.toIntArray()

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "column, 90.0, true",
        "column leaning right, 80.0, true",
        "column leaning left, 100.0, true",
        "line, 0.0, false",
        "blob, 0.0, false",
    )
    fun `lettering runs the way its ink reaches furthest, down a column at its own slant`(
        shape: String,
        angle: Double,
        down: Boolean,
    ) {
        val axis = TextAxis.of(ink(shape), width)!!

        axis.angle shouldBe (angle plusOrMinus 1.5)
        axis.down shouldBe down
    }

    @Test
    fun `a column's length runs along it and its thickness across it`() {
        val axis = TextAxis.of(ink("column"), width)!!

        axis.length shouldBe (100.0 plusOrMinus 0.5)
        axis.thickness shouldBe (5.0 plusOrMinus 0.5)
        axis.midX shouldBe (12.0 plusOrMinus 0.5)
        axis.midY shouldBe (49.5 plusOrMinus 0.5)
    }

    @Test
    fun `no ink has no axis`() {
        TextAxis.of(IntArray(0), width) shouldBe null
    }
}
