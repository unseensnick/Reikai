package reikai.util

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** A decimal written in the locale's own digits and mark reads as the number Kotlin parses. */
class AsciiDecimalTest {

    @ParameterizedTest(name = "\"{0}\" -> \"{1}\"")
    @CsvSource(
        "'1.5', '1.5'",
        "'1,5', '1.5'",
        "'١٫٥', '1.5'",
        "'۱۲', '12'",
        "'twelve', 'twelve'",
    )
    fun `digits and the decimal mark are written as ASCII`(text: String, expected: String) {
        asciiDecimal(text) shouldBe expected
    }
}
