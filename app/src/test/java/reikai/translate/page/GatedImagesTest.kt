package reikai.translate.page

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.translate.TranslationCacheRepository
import reikai.translate.SpendGate
import reikai.translate.Stopped
import reikai.translate.TranslationStorage
import reikai.translate.engine.BoxStyle
import reikai.translate.engine.ReadsImages

class GatedImagesTest {

    private val asked = mutableListOf<String>()

    private val engine = object : ReadsImages {
        override val boxes = BoxStyle.entries.first()
        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String = "answer".also { asked += prompt }
    }

    @Test
    fun `an ask after the caller stopped wanting the chapter reaches no engine`() = runTest {
        var wanted = true
        val nothingStored = object : TranslationCacheRepository {
            override suspend fun get(keys: Collection<String>) = emptyMap<String, String>()
            override suspend fun put(entries: Map<String, String>) = Unit
            override suspend fun clear() = Unit
        }
        val answers =
            ImageAnswers(
                TranslationStorage(nothingStored, mockk(relaxed = true)).session(),
                "reader",
                { true },
            ) { true }
        val gated = GatedImages(engine, SpendGate({ wanted }) { true }, answers)
        val _ = gated.askAboutImage(ByteArray(0), "whole page")
        wanted = false

        shouldThrow<Stopped> { gated.askAboutImage(ByteArray(0), "close-up") }

        asked shouldBe listOf("whole page")
    }

    @Test
    fun `each image ask carries its gate, so the HTTP layer checks it at every retry`() = runTest {
        val gate = SpendGate({ true }) { true }
        var carried: SpendGate? = null
        val seeing = object : ReadsImages by engine {
            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String {
                carried = currentCoroutineContext()[SpendGate]
                return "answer"
            }
        }
        val answers =
            ImageAnswers(
                TranslationStorage(mockk(relaxed = true), mockk(relaxed = true)).session(),
                "r",
                { true },
            ) { true }

        val _ = GatedImages(seeing, gate, answers).askAboutImage(ByteArray(0), "whole page")

        carried shouldBe gate
    }
}
