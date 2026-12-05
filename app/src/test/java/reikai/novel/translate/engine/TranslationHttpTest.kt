package reikai.novel.translate.engine

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** A server's refusal reaches the user as its own sentence, never as the JSON it came in. */
class TranslationHttpTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("bodies")
    fun `an error body gives the server's own reason`(shape: String, body: String, reason: String?) {
        TranslationHttp.serverMessage(body) shouldBe reason
    }

    companion object {
        @JvmStatic
        fun bodies() = listOf(
            Arguments.of(
                "nested under error, as Anthropic and OpenAI send it",
                """{"type":"error","error":{"type":"invalid_request_error","message":"Key not scoped."}}""",
                "Key not scoped.",
            ),
            Arguments.of(
                "a top-level message, as DeepL sends it",
                """{"message":"Quota exceeded"}""",
                "Quota exceeded",
            ),
            Arguments.of(
                "a bare error, as LibreTranslate sends it",
                """{"error":"Invalid API key"}""",
                "Invalid API key",
            ),
            Arguments.of("plain text", "Service Unavailable", "Service Unavailable"),
            Arguments.of("a proxy's HTML page", "<html><body>502</body></html>", null),
            Arguments.of("JSON with no reason in it", """{"status":500}""", null),
        )
    }
}
