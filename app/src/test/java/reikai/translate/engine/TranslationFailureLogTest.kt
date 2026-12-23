package reikai.translate.engine

import io.kotest.matchers.shouldBe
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
}
