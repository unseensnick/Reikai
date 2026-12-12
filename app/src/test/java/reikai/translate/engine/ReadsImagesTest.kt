package reikai.translate.engine

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class ReadsImagesTest {

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(
        "gemini-flash-latest, YX_1000",
        "google/gemini-3.8-flash, YX_1000",
        "google/gemma-4-26b-a4b, YX_1000",
        "gemma-4-e4b, YX_1000",
        "qwen3-vl-32b-instruct, XY_1000",
        "Qwen/Qwen3-VL-8B, XY_1000",
        "claude-sonnet-5-5, PIXELS",
        "gpt-5.5, PIXELS",
    )
    fun `a model's box convention is read from its name`(model: String, style: BoxStyle) {
        boxStyleOf(model) shouldBe style
    }
}
