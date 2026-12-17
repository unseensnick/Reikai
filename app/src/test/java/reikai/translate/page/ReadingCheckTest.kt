package reikai.translate.page

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.engine.BoxStyle
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.page.image.Box
import java.io.File

class ReadingCheckTest {

    /** Answers every question with [answer]; null is a request that failed. */
    private class Engine(private val answer: String?) : ReadsImages {
        override val boxes = BoxStyle.PIXELS

        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String =
            answer ?: throw TranslationFailure("HTTP 429", ErrorCode.RATE_LIMITED)
    }

    private object Page : PageImage {
        override val width = 400
        override val height = 400

        override fun whole(maxSide: Int, maxPixels: Int) = EncodedImage(ByteArray(0), width, height)

        override fun numbered(boxes: List<Box>, maxSide: Int, maxPixels: Int) = whole(maxSide, maxPixels)

        override fun part(left: Int, top: Int, right: Int, bottom: Int, longSide: Int, outlines: List<Box>) =
            EncodedImage(ByteArray(0), longSide, longSide)
    }

    private fun region(top: Float, original: String, lettering: String) =
        PageRegion(PageBox(0.1f, top, 0.3f, top + 0.1f), original, lettering, letterBox = null)

    @Test
    fun `a doubted translated region takes its re-read only when the recognisers doubt the re-read less`() =
        runTest {
            val doubted = region(0.1f, "サイファー", "Cipher")
            val missed = region(0.3f, "ちがう", "Wrong")
            val noBetter = region(0.5f, "くせーし！", "Damn it!")
            val trusted = region(0.7f, "海へ", "To the sea")
            val untranslated = region(0.8f, "ゴゴゴ", "")
            val reread = mutableListOf<Int>()
            // How many characters of a reading both recognisers read another way
            val suspects = mapOf("サイファー" to 1, "ちがう" to 1, "くせーし！" to 1, "くやーっ!" to 1)

            val checked = ReadingCheck.checkedRegions(
                listOf(doubted, missed, noBetter, trusted, untranslated),
                Page.width,
                Page.height,
                vote = { { text -> suspects[text] ?: 0 } },
            ) { box ->
                reread += box.top
                when (box.top) {
                    40 -> "サーファー" to "Surfer"
                    200 -> "くやーっ!" to "Kuya-!"
                    else -> null
                }
            }

            checked shouldBe listOf(
                doubted.copy(original = "サーファー", lettering = "Surfer"),
                missed,
                noBetter,
                trusted,
                untranslated,
            )
            reread shouldBe listOf(40, 120, 200)
        }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "an answer with Japanese and its English | {\"original\": \"サーファー\", \"translation\": \"Surfer\"} | サーファー=Surfer",
            "an answer with no Japanese | {\"original\": \"Surfer\", \"translation\": \"Surfer\"} | ''",
            "an answer with no English | {\"original\": \"サーファー\", \"translation\": \"\"} | ''",
            "an answer that is not JSON | I cannot read this | ''",
            "a request that fails | | ''",
        ],
    )
    fun `a re-read keeps the first reading unless it answers Japanese and its English`(
        case: String,
        answer: String?,
        read: String?,
    ) = runTest {
        val again = ReadingCheck.retranslate(Engine(answer), Page, Box(40, 40, 120, 80), "English", emptyList())

        again?.let { (original, english) -> "$original=$english" }.orEmpty() shouldBe read.orEmpty()
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "Japanese, こんにちは, Hello, true",
        "Chinese, 你好, Hello, true",
        "Korean, 안녕, Hello, true",
        "untranslated, 안녕, '', false",
        "English already, Hello, Hello, false",
    )
    fun `a translated region in an original script is checked`(
        case: String,
        original: String,
        lettering: String?,
        checked: Boolean,
    ) {
        val region = PageRegion(PageBox(0f, 0f, 1f, 1f), original, lettering.orEmpty(), letterBox = null)

        ReadingCheck.isChecked(region) shouldBe checked
    }

    // The vote on 모는 제가 다 힘들어요 by a recogniser that read 보는제가다힘들어요; a re-read cut short holds no
    // character it doubts, but lacks what it read
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "the whole line fixed, 보는 제가 다 힘들어요, true",
        "fixed but two characters short, 보는 제가 다 힘들, true",
        "fixed but three characters short, 보는 제가 다 힘, false",
        "the same slip again, 모는 제가 다 힘들어요, false",
    )
    fun `a re-read takes a reading's place only where it is whole and doubted less`(
        case: String,
        again: String,
        taken: Boolean,
    ) {
        val first = "모는 제가 다 힘들어요"

        ReadingCheck.better(again, first) { ReadingVote.alone(it, "보는제가다힘들어요", first) } shouldBe taken
    }

    @Test
    fun `a doubted region's re-read is told the series' names and to keep them`() {
        val prompt = ReadingCheck.retranslate("English", listOf("相原" to "Aihara"))

        prompt.contains("相原 = Aihara") shouldBe true
        prompt.contains("keeping every name and form of address") shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "a reading of Japanese across lines, 'サー\nファー', サーファー",
        "a reading with no Japanese, Surfer, ''",
        "a reading of Korean, 보는 제가, 보는 제가",
    )
    fun `a transcription re-read counts only when it reads an original script`(
        case: String,
        answer: String,
        read: String?,
    ) =
        runTest {
            ReadingCheck.transcribe(Engine(answer), Page, Box(40, 40, 120, 80)).orEmpty() shouldBe read.orEmpty()
        }

    @Test
    fun `an Error opening Check readings reaches the caller rather than reading the page unchecked`() {
        // An Error (out of memory) is no missing file: swallowed, the next page's models open into the same shortage
        shouldThrow<OutOfMemoryError> { ReadingCheck.openIf(true, { throw OutOfMemoryError() }) { File("unused") } }
    }
}
