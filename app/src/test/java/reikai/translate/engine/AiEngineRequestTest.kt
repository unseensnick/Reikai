package reikai.translate.engine

import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** What Reikai asks of an AI engine beyond the prompt. */
class AiEngineRequestTest {

    @ParameterizedTest(name = "{0}, local {1}")
    @CsvSource(
        "qwen3-vl-32b-instruct, true, 'max_tokens,presence_penalty,reasoning_effort,repeat_penalty,temperature,top_k,top_p'",
        "qwen/qwen4-35b-a3b, true, 'max_tokens,presence_penalty,reasoning_effort,repeat_penalty,temperature,top_k,top_p'",
        "Qwen/Qwen3-VL-235B, false, 'max_tokens,presence_penalty,temperature,top_p'",
        "gpt-5.4-mini, false, ''",
        "gemma-4-e4b, true, ''",
    )
    fun `a Qwen model gets Qwen's sampling, its extra fields only on a local server`(
        model: String,
        local: Boolean,
        fields: String,
    ) {
        AiEngine.samplingOf(model, local, 4_096).keys.sorted().joinToString(",") shouldBe fields
    }

    @Test
    fun `a local Qwen is asked not to think, by the field LM Studio honours over its own switch`() {
        AiEngine.samplingOf("qwen/qwen4-35b-a3b", local = true, 4_096)["reasoning_effort"] shouldBe
            JsonPrimitive("none")
    }
}
