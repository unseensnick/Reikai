package reikai.translate.engine

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.util.messagesLogged

class TranslationFailureLogTest {

    @Test
    fun `an engine's failure is logged by its code, never the server's own text`() {
        val logged = messagesLogged {
            logTranslationFailure(TranslationFailure("Incorrect API key provided: sk-abc", ErrorCode.API_KEY_INVALID)) {
                "Page translation failed"
            }
        }

        logged shouldBe listOf("Page translation failed (API_KEY_INVALID)")
    }

    // What an engine or OkHttp throws can quote the address it was asked at, and the key in it, in any cause's message
    @Test
    fun `any other failure is logged by its kinds and where it was thrown, never its messages`() {
        val cause = IllegalArgumentException("Invalid URL: sk-abc").apply {
            stackTrace = arrayOf(StackTraceElement("Extension", "parse", "Extension.kt", 42))
        }
        val e = IllegalStateException("at https://mt.example/sk-abc", cause)

        val logged = messagesLogged { logTranslationFailure(e) { "Page translation failed" } }.single()

        logged shouldNotContain "sk-abc"
        logged shouldContain "IllegalStateException"
        logged shouldContain "IllegalArgumentException"
        logged shouldContain "TranslationFailureLogTest"
        logged shouldContain "Extension.parse(Extension.kt:42)"
    }
}
