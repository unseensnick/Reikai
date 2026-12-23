@file:OptIn(EngineTransport::class)

package reikai.translate.engine

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.reader.ChapterRetryCooldown.RETRY_COOLDOWN_MS
import reikai.translate.Ask
import reikai.translate.Asked
import reikai.translate.ModelsState
import reikai.translate.PaidRequests
import reikai.translate.SpendGate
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
        val engine = GeminiNanoEngine(nano, backgroundScope, {}) { 0L }

        (engine.readiness("ko", "en") to engine.isAvailable()) shouldBe (readiness to offered)
    }

    @Test
    fun `a phone whose AICore fails to answer cannot translate, rather than failing the caller`() = runTest {
        val nano = mockk<GeminiNano> { coEvery { status() } throws IllegalStateException("AICore is not installed") }

        GeminiNanoEngine(nano, backgroundScope, {}) { 0L }.readiness("ko", "en") shouldBe Readiness.UNSUPPORTED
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
        val engine = GeminiNanoEngine(nano, backgroundScope, {}) { 0L }

        val results = listOf("가", "나").map { text ->
            async { engine.translate(TranslationRequest(listOf(text), "ko", "en")) }
        }.awaitAll()

        results shouldBe listOf(TranslationResult.Success(listOf("가")), TranslationResult.Success(listOf("나")))
        most shouldBe 1
    }

    @Test
    fun `a download AICore could not finish is announced and reads failed, not fetched again until asked`() = runTest {
        val nano = mockk<GeminiNano> {
            coEvery { status() } returns NanoStatus.DOWNLOADABLE
            coEvery { download() } returns false
        }
        val engine = GeminiNanoEngine(nano, this, {}) { testScheduler.currentTime }
        val announced = mutableListOf<ModelsState>()
        backgroundScope.launch { engine.modelsChanged.collect { announced += engine.models.value } }
        runCurrent()

        val _ = engine.readiness("ko", "en")
        runCurrent()
        announced shouldBe listOf(ModelsState.FAILED)
        val failed = engine.readiness("ko", "en")
        engine.retryModels()
        val asked = engine.readiness("ko", "en")
        runCurrent()

        (failed to asked) shouldBe (Readiness.FAILED to Readiness.DOWNLOADING)
        coVerify(exactly = 2) { nano.download() }
    }

    @Test
    fun `a failed model is left alone for the cooldown, then followed again at the next ask`() = runTest {
        val nano = mockk<GeminiNano> {
            coEvery { status() } returns NanoStatus.DOWNLOADING
            coEvery { download() } returns false
        }
        val engine = GeminiNanoEngine(nano, this, {}) { testScheduler.currentTime }
        val _ = engine.readiness("ko", "en")
        runCurrent()

        advanceTimeBy(RETRY_COOLDOWN_MS - 1)
        val inside = engine.readiness("ko", "en")
        advanceTimeBy(1)
        val after = engine.readiness("ko", "en")
        runCurrent()

        (inside to after) shouldBe (Readiness.FAILED to Readiness.DOWNLOADING)
        coVerify(exactly = 2) { nano.download() }
    }

    @ParameterizedTest(name = "AICore {0}: downloaded before the network allows {1}")
    @CsvSource("DOWNLOADABLE, false", "DOWNLOADING, true")
    fun `a fetch waits for a network the settings allow, unless AICore is already downloading`(
        status: NanoStatus,
        followed: Boolean,
    ) = runTest {
        val allowed = CompletableDeferred<Unit>()
        val nano = mockk<GeminiNano> {
            coEvery { status() } returns status
            coEvery { download() } returns true
        }
        val engine = GeminiNanoEngine(nano, backgroundScope, { allowed.await() }) { 0L }

        val _ = engine.readiness("ko", "en")
        runCurrent()
        val downloadedBefore = runCatching { coVerify { nano.download() } }.isSuccess
        allowed.complete(Unit)
        runCurrent()

        (downloadedBefore to engine.models.value) shouldBe (followed to ModelsState.READY)
    }

    @Test
    fun `a paragraph AICore refuses keeps the paragraphs it answered before it`() = runTest {
        val nano = mockk<GeminiNano> {
            coEvery { generate(any()) } coAnswers {
                val text = firstArg<String>().substringAfterLast("\n")
                if (text == "다") throw IllegalStateException("AICore is busy") else text
            }
        }
        val engine = GeminiNanoEngine(nano, backgroundScope, {}) { 0L }

        val kept = engine.kept(TranslationRequest(listOf("가", "나", "다", "라"), "ko", "en"))

        kept shouldBe (listOf("가", "나", null, null) to Asked.End.Failed(TranslationResult.Error("AICore is busy")))
    }

    @Test
    fun `a stop between paragraphs asks no more and keeps what was answered`() = runTest {
        var open = true
        val nano = mockk<GeminiNano> {
            coEvery { generate(any()) } coAnswers {
                open = false
                firstArg<String>().substringAfterLast("\n")
            }
        }
        val engine = GeminiNanoEngine(nano, backgroundScope, {}) { 0L }

        val kept = withContext(SpendGate({ open }) { true }) {
            engine.kept(TranslationRequest(listOf("가", "나"), "ko", "en"))
        }

        kept shouldBe (listOf("가", null) to Asked.End.Stopped(notAgreed = false))
    }

    // Asked as a caller asks, a paragraph a request: each text as kept, and how the call ended
    private suspend fun TranslationEngine.kept(request: TranslationRequest): Pair<List<String?>, Asked.End?> {
        val asks = request.texts.map { Ask(it, it) }
        val asked = PaidRequests().texts(this, asks, {
            request.copy(texts = it)
        }, { emptyMap() }, { _, it -> it }, { true })
        return asks.map { asked.answers[it] } to asked.end
    }
}
