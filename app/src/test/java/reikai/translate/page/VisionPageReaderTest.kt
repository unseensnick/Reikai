@file:OptIn(EngineTransport::class)

package reikai.translate.page

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import reikai.domain.translate.GlossaryTerm
import reikai.translate.engine.BoxStyle
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.ReadsImages
import reikai.translate.page.free.Detection
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster

// Under Robolectric, whose Bitmap crops and encodes the page as the phone does
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VisionPageReaderTest {

    // Reads the page as one line of 金田, then finds no text on its second look
    private class Engine : ReadsImages {
        override val boxes = BoxStyle.XY_1000
        val prompts = mutableListOf<String>()

        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String {
            prompts += prompt
            return if (prompt.startsWith("This manga page")) {
                """{"boxes": [{"n": 1, "kind": "caption", "text": "金田が来たぞ", "translation": "Kaneda is here"}]}"""
            } else {
                """{"original": "", "translation": ""}"""
            }
        }
    }

    private val engine = Engine()
    private val page = Raster(200, 200, IntArray(200 * 200) { -1 })

    private suspend fun read(bubbles: List<Box>): List<String> {
        val names = PageNames(
            listOf("金田" to "Kaneda", "藤原" to "Fujiwara").map { (source, target) ->
                GlossaryTerm(source, target, learned = true)
            },
        )
        val check = mockk<ReadingCheck> {
            every { vote(any(), any(), any(), any(), any()) } returns Vote({ 0 }, isUnheard = true)
        }
        val checking = VisionPageReader(
            engine.questions(),
            PageMode.RAW,
            "ja",
            "English",
            "en",
            checks = true,
            names,
            learn = null,
        ).read(page, Detection(BooleanArray(200 * 200), listOf(Box(60, 60, 140, 80)), bubbles))
        checking.vote(page) { check }
        return checking.checked(page).regions.map { it.lettering }
    }

    @Test
    fun `text invented on the art goes once the phone and a second look find none, and a bubble's stays`() = runTest {
        read(bubbles = emptyList()) shouldBe emptyList()
        read(bubbles = listOf(Box(40, 40, 160, 100))) shouldBe listOf("Kaneda is here")
    }

    @Test
    fun `the second look is told the learned names the first reading holds`() = runTest {
        val _ = read(bubbles = emptyList())

        engine.prompts.map { listOf("金田 = Kaneda" in it, "藤原 = Fujiwara" in it) } shouldBe
            listOf(listOf(true, true), listOf(true, false))
    }
}
