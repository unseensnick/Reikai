package reikai.translate.page

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.translate.Stopped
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
        val gated = GatedImages(engine) { wanted }
        val _ = gated.askAboutImage(ByteArray(0), "whole page")
        wanted = false

        shouldThrow<Stopped> { gated.askAboutImage(ByteArray(0), "close-up") }

        asked shouldBe listOf("whole page")
    }
}
