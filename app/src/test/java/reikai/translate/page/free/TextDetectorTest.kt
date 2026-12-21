package reikai.translate.page.free

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.TranslationPlanning

class TextDetectorTest {

    /** A pixel the model is a quarter sure of is text only when Find text is set to More. */
    @ParameterizedTest(name = "{0}: text {1}")
    @CsvSource("less, false", "normal, false", "more, true")
    fun `Find text decides how sure the model must be that a pixel is lettering`(choice: String, text: Boolean) {
        val threshold = TranslationPlanning.FIND_TEXT.getValue(choice)

        TextDetector.core(floatArrayOf(0.25f), 1, 1, 1, 1, threshold).single() shouldBe text
    }
}
