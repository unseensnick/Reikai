package reikai.translate.engine

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.reader.ChapterRetryCooldown.RETRY_COOLDOWN_MS
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.ModelsState
import reikai.translate.mlkit.MlKitTranslator

/** ML Kit's models: a missing one is fetched once in the background and announced when it lands. */
class MlKitEngineTest {

    private val landed = CompletableDeferred<Unit>()
    private val translator = mockk<MlKitTranslator> {
        every { included } returns true
        every { supports(any()) } answers { firstArg<String>() != "xx" }
        coEvery { isDownloaded(any()) } answers { firstArg<String>() == "en" }
        coEvery { download(any(), any()) } coAnswers { landed.await() }
    }
    private val preferences = TranslationPreferences(EmittingPreferenceStore())

    @Test
    fun `a missing model is fetched once and announced when it lands, not as it starts`() = runTest {
        val engine = MlKitEngine(translator, preferences, this) { testScheduler.currentTime }
        var announced = 0
        val watching = launch { engine.modelsChanged.collect { announced++ } }
        runCurrent()

        val first = engine.readiness("ko", "en")
        val second = engine.readiness("ko", "en")
        runCurrent()
        val whileFetching = announced
        landed.complete(Unit)
        runCurrent()
        watching.cancel()

        (whileFetching to announced) shouldBe (0 to 1)
        engine.models.value shouldBe mapOf("ko" to ModelsState.READY)
        (first to second) shouldBe (Readiness.DOWNLOADING to Readiness.DOWNLOADING)
        coVerify(exactly = 1) { translator.download("ko", false) }
    }

    @Test
    fun `a failed download wakes the chapter waiting on it, which then reads failed rather than fetching again`() =
        runTest {
            coEvery { translator.download(any(), any()) } throws IllegalStateException("no network")
            val engine = MlKitEngine(translator, preferences, this) { testScheduler.currentTime }
            val changes = mutableListOf<Map<String, ModelsState>>()
            val watching = launch { engine.modelsChanged.collect { changes += engine.models.value } }
            runCurrent()

            val _ = engine.readiness("ko", "en")
            runCurrent()
            val again = engine.readiness("ko", "en")
            watching.cancel()

            changes.last() shouldBe mapOf("ko" to ModelsState.FAILED)
            again shouldBe Readiness.FAILED
            coVerify(exactly = 1) { translator.download("ko", false) }
        }

    @Test
    fun `a pair whose models are on the device is ready`() = runTest {
        coEvery { translator.isDownloaded(any()) } returns true

        MlKitEngine(translator, preferences, this).readiness("ko", "en") shouldBe Readiness.READY
    }

    @Test
    fun `a language ML Kit does not have is unsupported`() = runTest {
        MlKitEngine(translator, preferences, this).readiness("xx", "en") shouldBe Readiness.UNSUPPORTED
    }

    @Test
    fun `a failed model is left alone for the cooldown, then fetched again at the next ask`() = runTest {
        coEvery { translator.download(any(), any()) } throws IllegalStateException("no network")
        val engine = MlKitEngine(translator, preferences, this) { testScheduler.currentTime }
        val _ = engine.readiness("ko", "en")
        runCurrent()

        advanceTimeBy(RETRY_COOLDOWN_MS - 1)
        val inside = engine.readiness("ko", "en")
        advanceTimeBy(1)
        val after = engine.readiness("ko", "en")
        runCurrent()

        (inside to after) shouldBe (Readiness.FAILED to Readiness.DOWNLOADING)
        coVerify(exactly = 2) { translator.download("ko", false) }
    }
}
