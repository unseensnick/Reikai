package reikai.translate.engine

import io.kotest.matchers.shouldBe
import logcat.LogPriority
import logcat.LogcatLogger
import org.junit.jupiter.api.Test
import reikai.translate.engine.TranslationResult.ErrorCode

class TranslationFailureLogTest {

    @Test
    fun `an engine's failure is logged by its code, never the server's own text`() {
        val logged = mutableListOf<String>()
        val logger = object : LogcatLogger {
            override fun log(priority: LogPriority, tag: String, message: String) {
                logged += message
            }
        }
        if (!LogcatLogger.isInstalled) LogcatLogger.install()
        LogcatLogger.loggers += logger

        try {
            logTranslationFailure(TranslationFailure("Incorrect API key provided: sk-abc", ErrorCode.API_KEY_INVALID)) {
                "Page translation failed"
            }
        } finally {
            LogcatLogger.loggers -= logger
        }

        logged shouldBe listOf("Page translation failed (API_KEY_INVALID)")
    }
}
