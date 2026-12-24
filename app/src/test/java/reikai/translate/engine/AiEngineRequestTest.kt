package reikai.translate.engine

import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** What Reikai asks of an AI engine beyond the prompt. */
class AiEngineRequestTest {

    @ParameterizedTest(name = "{0}, local {1}")
    @CsvSource(
        "qwen3-vl-32b-instruct, true, 'max_tokens,presence_penalty,repeat_penalty,temperature,top_k,top_p'",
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

    // A model that is handed the strings with no task beside them can copy dialogue back untranslated
    @ParameterizedTest(name = "{0} into {1}")
    @CsvSource(
        "ja, en, Translate each string from Japanese to English:",
        "auto, en, Translate each string from the language it is written in to English:",
        "en, fr, Translate each string from English to French:",
        "en, en, Rewrite each string in English as asked above:",
    )
    fun `the strings sent are led by what to do with them, a rewrite told to rewrite`(
        from: String,
        to: String,
        lead: String,
    ) {
        AiEngine.contractInput(listOf("a", "b"), TranslationRequest(emptyList(), from, to)) shouldBe
            "$lead\n" + """{"1":"a","2":"b"}"""
    }

    // Automatic asks a local Qwen not to think, since Qwen 3.6 and 4 read pages worse thinking, and leaves Gemma be
    @ParameterizedTest(name = "{0}, local {1}, thinking {2} -> {3}")
    @CsvSource(
        "qwen/qwen4-35b-a3b, true, auto, none",
        "google/gemma-4-26b-a4b, true, auto, ''",
        "google/gemma-4-26b-a4b, true, on, high",
        "qwen/qwen4-35b-a3b, true, on, high",
        "google/gemma-4-26b-a4b, true, off, none",
        "qwen/qwen4-35b-a3b, false, auto, ''",
        "qwen/qwen4-35b-a3b, false, off, ''",
    )
    fun `the Thinking setting asks a server on the user's machine for a reasoning effort`(
        model: String,
        local: Boolean,
        thinking: String,
        effort: String,
    ) {
        AiEngine.effortOf(model, local, thinking) shouldBe effort.ifEmpty { null }
    }

    // As each server words it, and two that only hold the word: a model's name, a failure of another kind
    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '`',
        value = [
            "HTTP 400: Invalid 'reasoning_effort' value: 'none'. Supported values: low, medium, high | true",
            "HTTP 400: invalid reasoning value: \"none\" (must be \"low\", \"medium\" or \"high\") | true",
            "HTTP 422: [{'type': 'literal_error', 'loc': ('body', 'reasoning_effort')}] | true",
            "HTTP 404: model \"phi4-reasoning\" not found | false",
            "HTTP 400: model \"phi4-reasoning\" is not loaded | false",
            "HTTP 413: the request with reasoning_effort is too long | false",
        ],
    )
    fun `only a server refusing the reasoning field counts as refusing it`(message: String, refuses: Boolean) {
        AiEngine.refusesThinking(TranslationFailure(message, TranslationResult.ErrorCode.UNKNOWN)) shouldBe refuses
    }

    @ParameterizedTest(name = "effort {0}: cap {1}")
    @CsvSource("none, 4096", "high, 16384")
    fun `a model asked to think gets room for its reasoning under the cap`(effort: String, cap: Int) {
        AiEngine.fieldsOf(AiPreset.CUSTOM, "qwen/qwen4-35b-a3b", local = true, 4_096, effort)["max_tokens"] shouldBe
            JsonPrimitive(cap)
    }
}
