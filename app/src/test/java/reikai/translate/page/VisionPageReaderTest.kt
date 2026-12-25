@file:OptIn(EngineTransport::class)

package reikai.translate.page

import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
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

    // 鉄格子模様, a wall's pattern the page read as text with no translation, read alone as [alone], beside a bubble
    private class Wall(private val bubble: String, private val alone: String) : ReadsImages {
        override val boxes = BoxStyle.XY_1000
        var asked = 0

        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String {
            asked++
            return if (prompt.startsWith("This manga page")) {
                """{"boxes": [{"n": 1, "kind": "caption", "text": "鉄格子模様", "translation": ""}, """ +
                    """{"n": 2, "kind": "speech", "text": "$bubble", "translation": "Hello"}]}"""
            } else {
                alone
            }
        }
    }

    // Each region the page ends with, with the requests it took
    private suspend fun wallRead(case: String): Pair<List<String>, Int> {
        val bubble = if (case == "a Korean page") "안녕하세요" else "こんにちは"
        val nothing = """{"text": "", "translation": ""}"""
        val engine = Wall(
            bubble,
            if (case ==
                "left untranslated alone"
            ) {
                nothing.replace("\"\",", "\"鉄格子模様\",")
            } else {
                nothing
            },
        )
        // Numbered from the right, as the page is read
        val pattern = Box(140, 20, 160, 120)
        val speech = Box(20, 20, 40, 120)
        val round = listOf(Box(10, 10, 50, 130)) +
            if (case == "in a bubble") listOf(Box(130, 10, 170, 130)) else emptyList()
        val check = mockk<ReadingCheck> {
            every { vote(any(), any(), any(), any(), "鉄格子模様") } returns Vote({ 0 }, isUnheard = case != "heard")
            every { vote(any(), any(), any(), any(), bubble) } returns
                Vote({ 0 }, isUnheard = case == "nothing on the page heard")
        }
        val checking = VisionPageReader(
            engine.questions(),
            PageMode.RAW,
            "ja",
            "English",
            "en",
            checks = case != "not checked",
            PageNames(emptyList()),
            learn = null,
        ).read(page, Detection(BooleanArray(200 * 200), listOf(pattern, speech), round))
        checking.vote(page) { check }
        val read = checking.checked(page).regions.map { it.original }.also { clearMocks(check) }
        return read to engine.asked
    }

    // The witness asks nothing: one request for the page and one for the pattern read alone
    @Test
    fun `text its own read finds none in goes only where the phone reads none there and can read the page`() = runTest {
        val stays = listOf("鉄格子模様", "こんにちは") to 2

        wallRead("unheard") shouldBe (listOf("こんにちは") to 2)
        wallRead("heard") shouldBe stays
        wallRead("in a bubble") shouldBe stays
        wallRead("nothing on the page heard") shouldBe stays
        wallRead("left untranslated alone") shouldBe stays
        wallRead("not checked") shouldBe stays
        wallRead("a Korean page") shouldBe (listOf("鉄格子模様", "안녕하세요") to 2)
    }

    // A sign of three big glyphs, 天魔殿, whose block holds only its top, boxed whole from a wider crop and read from a
    // close crop of that box, whose right edge (125 of 720 px) comes back from the region's fractions a pixel short
    private class Signs(private val close: String) : ReadsImages {
        override val boxes = BoxStyle.XY_1000
        val closeCrops = mutableListOf<List<Byte>>()

        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String = when {
            prompt.startsWith("This manga page") ->
                """{"boxes": [{"n": 1, "kind": "sign", "text": "天魔殿", "translation": "Demon Hall"}, """ +
                    """{"n": 2, "kind": "speech", "text": "こんにちは", "translation": "Hello"}]}"""
            prompt.startsWith("This crop from a manga page shows lettering drawn") ->
                """{"box": [200, 284, 329, 819], "text": "天魔殿大門", "translation": "Demon Hall Gate"}"""
            prompt.startsWith("Transcribe") -> close.also { closeCrops += jpeg.toList() }
            else -> """{"text": "天魔殿", "translation": "Demon Hall"}"""
        }
    }

    private suspend fun signsRead(engine: Signs, vote: Vote): List<String> {
        // Unlike pixels throughout, so no two crops are one image and no paper is found round the sign
        val art = Raster(720, 1500, IntArray(720 * 1500) { if (it * 7919 % 13 < 6) -1 else -0x1000000 })
        val columns = (0 until 6).map { Box(440 + 30 * it, 910, 452 + 30 * it, 1150) }
        val check = mockk<ReadingCheck> {
            every { vote(any(), any(), any(), any(), "こんにちは") } returns Vote({ 0 })
            every { vote(any(), any(), any(), any(), "天魔殿大門") } returns vote
        }
        val checking = VisionPageReader(
            engine.questions(),
            PageMode.RAW,
            "ja",
            "English",
            "en",
            checks = true,
            PageNames(emptyList()),
            learn = null,
        ).read(
            art,
            Detection(
                BooleanArray(720 * 1500),
                listOf(Box(80, 160, 120, 290)) + columns,
                listOf(Box(420, 890, 622, 1170)),
            ),
        )
        checking.vote(art) { check }
        // The mock holds on to every page it was handed, for as long as the suite's process lives
        clearMocks(check)
        return checking.checked(art).regions.map { it.lettering }
    }

    // Read twice by the engine already, so one blank look does not outweigh them, and silence alone asks for none
    @Test
    fun `a drawing read whole stays, unheard or not, and is not looked at again for silence`() = runTest {
        val blank = Signs("""{"original": "", "translation": ""}""")

        signsRead(blank, Vote({ 0 }, isUnheard = true)) shouldBe listOf("Demon Hall Gate", "Hello")
        blank.closeCrops.size shouldBe 1
        signsRead(blank, Vote({ 1 }, isUnheard = true)) shouldBe listOf("Demon Hall Gate", "Hello")
    }

    // The crop is part of the key an answer is kept by, so a crop a pixel off would be paid for again
    @Test
    fun `a doubted drawing read whole is looked at again by the crop already answered`() = runTest {
        val engine = Signs("""{"original": "天魔殿大門", "translation": "Demon Hall Gate"}""")

        val _ = signsRead(engine, Vote({ 1 }))

        engine.closeCrops.size shouldBe 2
        engine.closeCrops.distinct().size shouldBe 1
    }
}
