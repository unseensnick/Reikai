package reikai.translate.engine

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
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
    fun `a missing model is fetched once and announced when it lands`() = runTest {
        val engine = MlKitEngine(translator, preferences, this)

        val first = engine.readiness("ko", "en")
        val second = engine.readiness("ko", "en")
        val announced = async { engine.modelsReady.first() }
        runCurrent()
        landed.complete(Unit)

        announced.await()
        (first to second) shouldBe (Readiness.DOWNLOADING to Readiness.DOWNLOADING)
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
}
