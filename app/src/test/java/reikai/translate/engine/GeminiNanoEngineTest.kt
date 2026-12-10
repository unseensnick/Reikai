package reikai.translate.engine

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.mlkit.GeminiNano
import reikai.translate.mlkit.NanoStatus

/** Gemini Nano over a device answering as AICore does, since no phone here runs it. */
class GeminiNanoEngineTest {

    @ParameterizedTest(name = "{0}: {1}, offered {2}")
    @CsvSource(
        "AVAILABLE, READY, true",
        "DOWNLOADABLE, DOWNLOADING, true",
        "DOWNLOADING, DOWNLOADING, true",
        "UNAVAILABLE, UNSUPPORTED, false",
    )
    fun `a phone's model status decides whether a chapter can be translated and the engine offered`(
        status: NanoStatus,
        readiness: Readiness,
        offered: Boolean,
    ) = runTest {
        val nano = mockk<GeminiNano>(relaxed = true) { coEvery { status() } returns status }
        val engine = GeminiNanoEngine(nano, backgroundScope)

        (engine.readiness("ko", "en") to engine.isAvailable()) shouldBe (readiness to offered)
    }

    @Test
    fun `a phone whose AICore fails to answer cannot translate, rather than failing the caller`() = runTest {
        val nano = mockk<GeminiNano> { coEvery { status() } throws IllegalStateException("AICore is not installed") }

        GeminiNanoEngine(nano, backgroundScope).readiness("ko", "en") shouldBe Readiness.UNSUPPORTED
    }

    @Test
    fun `two chapters translating at once ask the model one prompt at a time`() = runTest {
        var inFlight = 0
        var most = 0
        val nano = mockk<GeminiNano> {
            coEvery { generate(any()) } coAnswers {
                most = maxOf(most, ++inFlight)
                delay(100)
                inFlight--
                firstArg<String>().substringAfterLast("\n")
            }
        }
        val engine = GeminiNanoEngine(nano, backgroundScope)

        val results = listOf("가", "나").map { text ->
            async { engine.translate(TranslationRequest(listOf(text), "ko", "en")) }
        }.awaitAll()

        results shouldBe listOf(TranslationResult.Success(listOf("가")), TranslationResult.Success(listOf("나")))
        most shouldBe 1
    }

    @Test
    fun `a download AICore could not finish reads failed rather than fetching again, until asked`() = runTest {
        val nano = mockk<GeminiNano> {
            coEvery { status() } returns NanoStatus.DOWNLOADABLE
            coEvery { download() } returns false
        }
        val engine = GeminiNanoEngine(nano, this)

        val _ = engine.readiness("ko", "en")
        runCurrent()
        val failed = engine.readiness("ko", "en")
        engine.retryModels()
        val asked = engine.readiness("ko", "en")
        runCurrent()

        (failed to asked) shouldBe (Readiness.FAILED to Readiness.DOWNLOADING)
        coVerify(exactly = 2) { nano.download() }
    }
}
