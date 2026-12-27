@file:OptIn(EngineTransport::class)

package reikai.translate.page

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.library.StoredType
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.TranslationCacheRepository
import reikai.translate.PaidRequests
import reikai.translate.SpendGate
import reikai.translate.TranslationStorage
import reikai.translate.engine.BoxStyle
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.page.image.Box
import reikai.translate.page.image.Paper
import reikai.translate.page.image.TextBlock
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
                { it.box.inPixels(Page.width, Page.height) },
                vote = { Vote({ text -> suspects[text] ?: 0 }) },
                mayGo = { true },
            ) { box, _, _ ->
                reread += box.top
                when (box.top) {
                    40 -> look("サーファー", "Surfer")
                    200 -> look("くやーっ!", "Kuya-!")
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

    private fun look(original: String, translation: String) =
        SecondLook(AcceptedAnswer.of(original, translation, "en"), isEmpty = false)

    // Test Pages JA page 4: a line lettered on a drawn pig's head, which the second look answers as no text. Only that
    // answer, over the art, of a reading neither recogniser heard, drops it; a failed look or any words leave it
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "both find no text on the art | true | 0 | true | {\"original\": \"\", \"translation\": \"\"} | true | ''",
            "doubted as well | true | 1 | true | {\"original\": \"\", \"translation\": \"\"} | true | ''",
            "in a bubble | true | 1 | false | {\"original\": \"\", \"translation\": \"\"} | true | Cipher",
            "in a bubble and undoubted | true | 0 | false | {\"original\": \"\", \"translation\": \"\"} | false | Cipher",
            "a character of it heard | false | 1 | true | {\"original\": \"\", \"translation\": \"\"} | true | Cipher",
            "heard and undoubted | false | 0 | true | {\"original\": \"\", \"translation\": \"\"} | false | Cipher",
            "the look fails | true | 1 | true | | true | Cipher",
            "the look is garbled | true | 1 | true | no text | true | Cipher",
            "the look reads Latin letters | true | 1 | true | {\"original\": \"SAKU\", \"translation\": \"\"} | true | Cipher",
            "an error object | true | 1 | true | {\"error\": \"busy\"} | true | Cipher",
            "an empty object | true | 1 | true | {} | true | Cipher",
            "the text under another key | true | 1 | true | {\"text\": \"金田が来たぞ\", \"translation\": \"\"} | true | Cipher",
            "fields of the wrong kind | true | 1 | true | {\"original\": [\"金田\"], \"translation\": null} | true | Cipher",
            "no translation field | true | 1 | true | {\"original\": \"\"} | true | Cipher",
            "a null translation | true | 1 | true | {\"original\": \"\", \"translation\": null} | true | Cipher",
            "a sound without its text | true | 1 | true | {\"original\": \"\", \"translation\": \"Boom\"} | true | Cipher",
        ],
    )
    fun `invented text goes only where the vote and the second look both find none over the art`(
        case: String,
        unheard: Boolean,
        doubts: Int,
        onArt: Boolean,
        answer: String?,
        askedAgain: Boolean,
        lettered: String?,
    ) = runTest {
        var asked = false

        val checked = ReadingCheck.checkedRegions(
            listOf(region(0.1f, "サイファー", "Cipher")),
            { it.box.inPixels(Page.width, Page.height) },
            vote = { Vote({ doubts }, unheard) },
            mayGo = { onArt },
        ) { box, _, _ ->
            asked = true
            retranslated(Engine(answer).questions(), box)
        }

        checked.joinToString { it.lettering } shouldBe lettered.orEmpty()
        asked shouldBe askedAgain
    }

    // A bubble the detector found, a balloon it missed, and text on the page's own paper or the art
    @Test
    fun `a box meeting a bubble or a balloon is not over the art`() {
        val box = Box(40, 40, 120, 80)
        val away = Box(200, 200, 300, 300)
        fun on(isBalloon: Boolean, paper: Box) = TextBlock(box, listOf(box), paper = Paper(paper, isBalloon))

        ReadingCheck.isOnArt(box, emptyList(), listOf(away)) shouldBe true
        ReadingCheck.isOnArt(box, emptyList(), listOf(Box(100, 60, 300, 300))) shouldBe false
        ReadingCheck.isOnArt(box, listOf(on(isBalloon = true, box)), emptyList()) shouldBe false
        ReadingCheck.isOnArt(box, listOf(on(isBalloon = true, away)), emptyList()) shouldBe true
        ReadingCheck.isOnArt(box, listOf(on(isBalloon = false, box)), emptyList()) shouldBe true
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
        val again = retranslated(Engine(answer).questions(), Box(40, 40, 120, 80))

        again?.answer?.let { "${it.original}=${it.translation}" }.orEmpty() shouldBe read.orEmpty()
    }

    // Only the network's failure passes by itself: a page left unfinished for any other could be so for good over an
    // opinion
    @ParameterizedTest(name = "{0}: leaves the page unfinished {1}")
    @CsvSource(
        "NETWORK_ERROR, true",
        "RATE_LIMITED, false",
        "SERVICE_UNAVAILABLE, false",
        "DECLINED, false",
        "TEXT_TOO_LONG, false",
    )
    fun `a re-read that fails keeps the first reading, the page cut off only by the network`(
        code: ErrorCode,
        cutOff: Boolean,
    ) =
        runTest {
            val engine = object : ReadsImages {
                override val boxes = BoxStyle.PIXELS

                override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String =
                    throw TranslationFailure("failed", code)
            }.questions()
            val box = Box(40, 40, 120, 80)

            val asked = List(2) { SecondReadings(engine) }
            val read = listOf(
                ReadingCheck.transcribe(asked[0], Page, box),
                ReadingCheck.retranslate(asked[1], Page, box, "English", "en", emptyList()),
            )

            read shouldBe listOf(null, null)
            asked.map { it.cutOff?.code } shouldBe List(2) { code.takeIf { cutOff } }
        }

    @Test
    fun `Retry after a re-read the network cut off asks that one alone, the re-reads before it kept`() = runTest {
        val rows = mutableMapOf<String, String>()
        val asked = mutableListOf<String>()
        var online = false
        val engine = object : ReadsImages {
            override val boxes = BoxStyle.PIXELS

            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String {
                asked += jpeg.decodeToString()
                if (asked.size > 1 && !online) throw TranslationFailure("offline", ErrorCode.NETWORK_ERROR)
                return """{"original": "サーファー", "translation": "Surfer"}"""
            }
        }
        // Named by the crop, so the answers kept for two crops are two
        val page = object : PageImage by Page {
            override fun part(left: Int, top: Int, right: Int, bottom: Int, longSide: Int, outlines: List<Box>) =
                EncodedImage("$top".encodeToByteArray(), longSide, longSide)
        }
        val regions = listOf(region(0.1f, "サイファー", "Cipher"), region(0.5f, "サイファー", "Cipher"))
        suspend fun checked(asked: SecondReadings) = ReadingCheck.checkedRegions(
            regions,
            { it.box.inPixels(Page.width, Page.height) },
            vote = { Vote({ text -> if (text == "サイファー") 1 else 0 }) },
            mayGo = { true },
        ) { box, _, _ -> ReadingCheck.retranslate(asked, page, box, "English", "en", emptyList()) }.map { it.lettering }

        val first = SecondReadings(gated(engine, rows))
        checked(first) shouldBe listOf("Surfer", "Cipher")
        online = true
        val retry = SecondReadings(gated(engine, rows))

        checked(retry) shouldBe listOf("Surfer", "Surfer")
        listOf(first, retry).map { it.cutOff?.code } shouldBe listOf(ErrorCode.NETWORK_ERROR, null)
        asked.groupingBy { it }.eachCount().values.toList() shouldBe listOf(1, 2)
    }

    // Repeated to a charging engine it would fail as unanswered, and the page with it
    @Test
    fun `a question the network cut off is asked once for a page`() = runTest {
        var asked = 0
        val engine = object : ReadsImages {
            override val boxes = BoxStyle.PIXELS

            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String {
                asked++
                throw TranslationFailure("offline", ErrorCode.NETWORK_ERROR)
            }
        }
        val second = SecondReadings(engine.questions())

        val read = List(2) { second.readAboutImage(ByteArray(1), "question") { it } }

        (read to asked) shouldBe (listOf(null, null) to 1)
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
            ReadingCheck.transcribe(
                SecondReadings(Engine(answer).questions()),
                Page,
                Box(40, 40, 120, 80),
            ).orEmpty() shouldBe
                read.orEmpty()
        }

    @Test
    fun `an Error opening Check readings reaches the caller rather than reading the page unchecked`() {
        // An Error (out of memory) is no missing file: swallowed, the next page's models open into the same shortage
        shouldThrow<OutOfMemoryError> { ReadingCheck.opened({ throw OutOfMemoryError() }) { File("unused") } }
    }

    // Through the run's gated asks and cache, so what a first run kept is what a second one reads
    private fun gated(engine: ReadsImages, rows: MutableMap<String, String>) = GatedImages(
        engine,
        SpendGate({ true }) { true },
        ImageAnswers(
            TranslationStorage(
                object : TranslationCacheRepository {
                    override suspend fun get(keys: Collection<String>) = rows.filterKeys { it in keys }
                    override suspend fun put(
                        entries: Map<String, String>,
                        chapter: CachedChapter?,
                    ) = rows.putAll(entries)
                    override suspend fun forget(
                        keys: Collection<String>,
                        chapters: Collection<CachedChapter>,
                    ) = Unit
                    override suspend fun clear() = rows.clear()
                },
                mockk(relaxed = true),
                NoPendingCarries,
            ).session(),
            IMAGE_CHAPTER,
            "en",
            Long.MAX_VALUE,
            "reader",
            null,
            PaidRequests(),
            { true },
        ) { true },
    )

    // Answers each question in turn
    private class Turns(vararg answers: String) : ReadsImages {
        override val boxes = BoxStyle.PIXELS
        private val left = ArrayDeque(answers.toList())
        var asked = 0

        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String) = left.removeFirst().also { asked++ }
    }

    private suspend fun retranslated(engine: ImageQuestions, box: Box) =
        ReadingCheck.retranslate(SecondReadings(engine), Page, box, "English", "en", emptyList())

    // A re-read the vote doubts less can still fail to answer: its translation the original handed back, still holding
    // kana in English, or a JSON null that would letter the word "null"
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "the original handed back | {\"original\": \"サーファー\", \"translation\": \"サーファー\"}",
            "English holding kana | {\"original\": \"サーファー\", \"translation\": \"Surfer サーファー\"}",
            "a null translation | {\"original\": \"サーファー\", \"translation\": null}",
        ],
    )
    fun `a doubted region keeps its first answer over a re-read that does not answer it`(
        case: String,
        answer: String,
    ) = runTest {
        val doubted = region(0.1f, "サイファー", "Cipher")

        val checked = ReadingCheck.checkedRegions(
            listOf(doubted),
            { it.box.inPixels(Page.width, Page.height) },
            vote = { Vote({ text -> if (text == "サイファー") 1 else 0 }) },
            mayGo = { true },
        ) { box, _, _ -> retranslated(Engine(answer).questions(), box) }

        checked shouldBe listOf(doubted)
    }

    // The page read handed the original back, so the region holds its page back: a re-read that gives it nothing, or
    // that the vote refuses, would be replayed on every Retry
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "not JSON | I cannot read this",
            "a null translation | {\"original\": \"サーファー\", \"translation\": null}",
            "no text, where the vote heard some | {\"original\": \"\", \"translation\": \"\"}",
            "as doubted as the first | {\"original\": \"サイファー\", \"translation\": \"Cipher\"}",
        ],
    )
    fun `a region with no English is read again on Retry until its re-read is one it takes`(
        case: String,
        useless: String,
    ) = runTest {
        val rows = mutableMapOf<String, String>()
        val engine = Turns(useless, """{"original": "サーファー", "translation": "Surfer"}""")
        suspend fun checked() = ReadingCheck.checkedRegions(
            listOf(region(0.1f, "サイファー", "サイファー")),
            { it.box.inPixels(Page.width, Page.height) },
            vote = { Vote({ text -> if (text == "サイファー") 1 else 0 }) },
            mayGo = { true },
        ) { box, _, uses ->
            ReadingCheck.retranslate(
                SecondReadings(gated(engine, rows)),
                Page,
                box,
                "English",
                "en",
                emptyList(),
                uses = uses,
            )
        }.map { it.lettering }

        val lettered = listOf(checked(), checked())

        lettered shouldBe listOf(listOf("サイファー"), listOf("Surfer"))
        engine.asked shouldBe 2
    }

    // Paid for, a failed answer is kept and the first reading stands until Translate again; an empty reply can be a
    // passing fault, so Retry asks once more
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "the original handed back | {\"original\": \"東京駅\", \"translation\": \"東京駅\"} | 1",
            "a null translation | {\"original\": \"東京駅\", \"translation\": null} | 1",
            "not JSON | I cannot read this | 1",
            "nothing | '' | 2",
        ],
    )
    fun `a re-read that does not answer is paid for again on Retry only where it was empty`(
        case: String,
        first: String,
        asked: Int,
    ) = runTest {
        val rows = mutableMapOf<String, String>()
        val engine = Turns(first, """{"original": "東京駅", "translation": "Tokyo Station"}""")

        val read = listOf(1, 2).map { retranslated(gated(engine, rows), Box(40, 40, 120, 80)) }

        read.map { it?.answer?.let { a -> "${a.original}=${a.translation}" } } shouldBe
            listOf(null, "東京駅=Tokyo Station".takeIf { asked == 2 })
        engine.asked shouldBe asked
    }

    // Either reads no original, so the check keeps the first reading. A refusal is kept, or each Retry would pay for it
    // again; an empty reply can be a passing fault, so Retry asks once more
    @ParameterizedTest(name = "answered {0}: Retry reads {1}")
    @CsvSource("I cannot read this, ", "'', 東京駅")
    fun `a transcription re-read that reads no original is asked again on Retry only where it was empty`(
        first: String,
        retried: String?,
    ) = runTest {
        val rows = mutableMapOf<String, String>()
        val engine = Turns(first, "東京駅")

        val read = listOf(1, 2).map {
            gated(engine, rows).let { ReadingCheck.transcribe(SecondReadings(it), Page, Box(40, 40, 120, 80)) }
        }

        read shouldBe listOf(null, retried)
    }
}
