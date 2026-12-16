package reikai.translate.page

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.translate.TranslationCacheRepository
import reikai.translate.TranslationStorage
import reikai.translate.engine.BoxStyle
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.page.image.Box

class PageReaderTest {

    /** Answers each question in turn; a null answer is a request that failed. */
    private class Engine(override val boxes: BoxStyle, vararg answers: String?) : ReadsImages {
        private val left = ArrayDeque(answers.toList())

        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String =
            left.removeFirst() ?: throw TranslationFailure("HTTP 429", ErrorCode.RATE_LIMITED)
    }

    /**
     * Answers by question: the page read, raw or overlaid, with [whole], each red-box read, alone or paired, in turn from [reads] (blank
     * once they run out), and anything else, a close-up, with the whole crop.
     */
    private class ByQuestion(private val whole: String, vararg reads: String) : ReadsImages {
        override val boxes = BoxStyle.XY_1000
        private val left = ArrayDeque(reads.toList())

        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String = when {
            prompt.startsWith("List every") || prompt.startsWith("On this manga page") -> whole
            prompt.startsWith("Read the Japanese") || prompt.contains("a red box and a blue box") ->
                left.removeFirstOrNull() ?: """{"text": "", "translation": ""}"""
            else -> """{"box": [0, 0, 1000, 1000]}"""
        }
    }

    /** The page read with [whole], the drawn-marks question with [marks], counted, any other with nothing found. */
    private class Marks(private val whole: String, private val marks: String) : ReadsImages {
        override val boxes = BoxStyle.XY_1000
        var asked = 0

        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String = when {
            prompt.startsWith("List every") || prompt.startsWith("On this manga page") -> whole
            prompt.startsWith("Look at the marks") -> marks.also { asked++ }
            prompt.startsWith("Read the Japanese") || prompt.contains("a red box and a blue box") ->
                """{"text": "", "translation": ""}"""
            else -> """{"box": [0, 0, 1000, 1000]}"""
        }
    }

    /** A page, 720 x 1500 unless said; a part is encoded at the long side asked for. */
    private class Sheet(override val width: Int = 720, override val height: Int = 1500) : PageImage {

        override fun whole(maxSide: Int, maxPixels: Int) = EncodedImage(ByteArray(0), width, height)

        override fun part(
            left: Int,
            top: Int,
            right: Int,
            bottom: Int,
            longSide: Int,
            outlines: List<Box>,
        ): EncodedImage {
            val scale = longSide.toFloat() / maxOf(right - left, bottom - top)
            return EncodedImage(ByteArray(0), ((right - left) * scale).toInt(), ((bottom - top) * scale).toInt())
        }
    }

    private suspend fun read(
        engine: ReadsImages,
        mode: PageMode = PageMode.OVERLAID,
        lines: List<Box> = emptyList(),
        page: PageImage = Sheet(),
        from: String = "ja",
    ) = PageReader(engine) { lines }.read(page, mode, from, "Spanish")

    @ParameterizedTest
    @EnumSource(BoxStyle::class)
    fun `a box in any engine's convention lands on the same part of the page`(style: BoxStyle) = runTest {
        // a quarter to half across, a tenth to a fifth down, in each convention
        val box = when (style) {
            BoxStyle.PIXELS -> "\"box\": [180, 150, 360, 300]"
            BoxStyle.YX_1000 -> "\"box_2d\": [100, 250, 200, 500]"
            BoxStyle.XY_1000 -> "\"box\": [250, 100, 500, 200]"
        }

        val regions = read(Engine(style, """{"regions": [{$box, "text": "x", "english": ""}]}"""))

        regions.single().box shouldBe PageBox(0.25f, 0.1f, 0.5f, 0.2f)
    }

    @Test
    fun `the close-up's box is mapped back onto the page, and the first read's English is kept`() = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [250, 100, 500, 200], "text": "x", "english": "HELLO"}]}""",
            // the whole crop, and a misreading of the English
            """{"english": "HALLO", "box": [0, 0, 1000, 1000]}""",
        )

        val region = read(engine).single()

        // the crop reaches 0.6 of the box's width plus 20 px sideways and a quarter of its height plus 20 px
        region.letterBox shouldBe PageBox(52f / 720, 92f / 1500, 488f / 720, 357f / 1500)
        region.lettering shouldBe "HELLO"
    }

    // As on a real page, the detector ran one line from the bubble's text into the note's first row, and the note's
    // next line sits below it, beside the bubble
    @ParameterizedTest(name = "original under the note {0}: {1}")
    @CsvSource("true, BUBBLE.|NOTE.", "false, BUBBLE. NOTE.")
    fun `a note beside a bubble on an overlaid page is read apart, unless it has no original to clean`(
        original: Boolean,
        lettered: String,
    ) = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [250, 100, 500, 200], "text": "x", "english": "BUBBLE. NOTE."}]}""",
            """{"english": "BUBBLE.", "box": [0, 0, 500, 500]}""",
            """{"red": {"english": "NOTE.", "original": $original}, "blue": {"english": "BUBBLE."}}""",
        )

        val regions = read(engine, lines = listOf(Box(200, 280, 440, 310), Box(380, 320, 440, 400)))

        regions.joinToString("|") { it.lettering } shouldBe lettered
    }

    // The engine is given one close-up answer only, so a close-up asked about the invented region fails the read
    @Test
    fun `a region the model invented over bare art is dropped before anything is asked about it`() = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [250, 100, 500, 200], "text": "x", "english": "BUBBLE."}, """ +
                """{"box": [250, 700, 500, 800], "text": "", "english": "THUD"}]}""",
            """{"english": "BUBBLE.", "box": [0, 0, 1000, 1000]}""",
        )

        val regions = read(engine, lines = listOf(Box(200, 160, 340, 190)))

        regions.map { it.lettering } shouldBe listOf("BUBBLE.")
    }

    // A page in Latin letters has its originals in them, so a real region whose box drifted off its text looks invented
    @ParameterizedTest(name = "{0} page in {1}: kept {2}")
    @CsvSource("RAW, ja, false", "RAW, ko, false", "RAW, fr, true", "OVERLAID, en, false")
    fun `a region over bare art is dropped only where a real one would have its original in the page's script`(
        mode: PageMode,
        from: String,
        kept: Boolean,
    ) = runTest {
        val engine = ByQuestion(
            """{"regions": [{"box": [250, 100, 500, 200], "text": "ア", "translation": "Hi", "english": "HI."}, """ +
                """{"box": [250, 700, 500, 800], "text": "BOOM", "translation": "CRACK", "english": "CRACK"}]}""",
        )

        val regions = read(engine, mode, listOf(Box(200, 160, 340, 190)), from = from)

        (regions.size == 2) shouldBe kept
    }

    @Test
    fun `a page read answered as a bare list of regions is read as the regions`() = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """[{"box": [250, 100, 500, 200], "text": "ア", "translation": "Hola"}]""",
            """{"box": [0, 0, 1000, 1000]}""",
        )

        read(engine, PageMode.RAW).single().lettering shouldBe "Hola"
    }

    @Test
    fun `a page read answered as a bare list of strings is asked for again`() = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """["Hola"]""",
            """{"regions": [{"box": [250, 100, 500, 200], "text": "ア", "translation": "Hola"}]}""",
            """{"box": [0, 0, 1000, 1000]}""",
        )

        read(engine, PageMode.RAW).single().lettering shouldBe "Hola"
    }

    @Test
    fun `a raw page's regions are lettered with their translation`() = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [250, 100, 500, 200], "text": "ア", "translation": "Hola"}]}""",
            """{"box": [0, 0, 1000, 1000]}""",
        )

        read(engine, PageMode.RAW).single().lettering shouldBe "Hola"
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = ["answered blank | ''", "copied back | お前"])
    fun `a raw page's region the whole read left unanswered is read once more alone`(
        case: String,
        translation: String,
    ) = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [250, 100, 500, 200], "text": "お前", "translation": "$translation"}]}""",
            """{"text": "お前", "translation": "You"}""",
            """{"box": [0, 0, 1000, 1000]}""",
        )

        read(engine, PageMode.RAW).single().lettering shouldBe "You"
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "read whole | {\"text\": \"一二\", \"translation\": \"One and two\"} | One and two",
            "read unusable | not an answer | One two",
            "read only in part | {\"text\": \"一\", \"translation\": \"One\"} | One two",
            "read with Chinese in its English | {\"text\": \"一二\", \"translation\": \"One 和 two\"} | One two",
        ],
    )
    fun `a raw page's caption read a line at a time is joined, then read again whole`(
        case: String,
        again: String,
        lettering: String,
    ) = runTest {
        // Two lines 15 px high at 300 and 330 px; the model boxes each, a line high, at 270..300 and 300..330
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [100, 180, 500, 200], "text": "一", "translation": "One"},""" +
                """ {"box": [100, 200, 500, 220], "text": "二", "translation": "two"}]}""",
            again,
            """{"box": [0, 0, 1000, 1000]}""",
        )
        val lines = listOf(Box(80, 300, 360, 315), Box(80, 330, 340, 345))

        read(engine, PageMode.RAW, lines).single().lettering shouldBe lettering
    }

    @ParameterizedTest(name = "{0}, its crop answered lettering {1}")
    @CsvSource("三, false, '', 1", "三, true, Three!, 1", "ゴシ, false, Gosh, 0")
    fun `a single stroke-like character goes when its crop shows drawn marks, and only such is asked`(
        original: String,
        lettering: Boolean,
        kept: String,
        asks: Int,
    ) = runTest {
        val engine = Marks(
            """{"regions": [{"box": [100, 195, 500, 215], "text": "$original", "translation": "${kept.ifEmpty {
                "Three!"
            }}"}]}""",
            """{"lettering": $lettering}""",
        )

        val regions = read(engine, PageMode.RAW, listOf(Box(80, 300, 360, 315)))

        (regions.joinToString { it.lettering } to engine.asked) shouldBe (kept to asks)
    }

    @Test
    fun `a caption the whole read left out is read as one region, though its lines are read apart`() = runTest {
        // Two lines 15 px high, 15 px apart: the missed-text pass reads each on its own
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": []}""",
            """{"text": "一", "translation": "One"}""",
            """{"text": "二", "translation": "two"}""",
            """{"text": "一二", "translation": "One and two"}""",
            """{"box": [0, 0, 1000, 1000]}""",
        )
        val lines = listOf(Box(80, 300, 360, 315), Box(80, 330, 340, 345))

        read(engine, PageMode.RAW, lines).single().lettering shouldBe "One and two"
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "its crop shows nothing | {\"text\": \"\", \"translation\": \"\"} | Engineers too",
            "its crop cannot be read | not an answer | Engineers too",
            "its crop reads it back | {\"text\": \"工程\", \"translation\": \"Works\"} | Works, Engineers too",
        ],
    )
    fun `a caption boxed far off its text is read where it is, and the stray box goes unless its crop shows text`(
        case: String,
        crop: String,
        lettering: String,
    ) = runTest {
        // The model boxes the caption 120 px above its line, over the art; the missed pass finds the line
        val engine = ByQuestion(
            """{"regions": [{"box": [100, 100, 500, 120], "text": "工程單位", "translation": "Units"}]}""",
            """{"red": {"text": "對於公路，工程單位也", "translation": "Engineers too"},""" +
                """ "blue": {"text": "", "translation": ""}, "same_bubble": false}""",
            crop,
        )

        val regions = read(engine, PageMode.RAW, listOf(Box(80, 300, 360, 315)))

        regions.joinToString { it.lettering } shouldBe lettering
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("blankRereads")
    fun `Retry after a read answered blank asks that question again and replays the page read`(
        case: String,
        lines: List<Box>,
        whole: String,
        blank: String,
        answered: String,
        lettering: List<String>,
        retried: List<String>,
    ) = runTest {
        val storage = TranslationStorage(
            object : TranslationCacheRepository {
                val rows = mutableMapOf<String, String>()
                override suspend fun get(keys: Collection<String>) = rows.filterKeys { it in keys }
                override suspend fun put(entries: Map<String, String>) = rows.putAll(entries)
                override suspend fun clear() = rows.clear()
            },
            mockk(relaxed = true),
        )
        val engine = ByQuestion(whole, blank, answered)
        val asked = mutableListOf<String>()
        val counted = object : ReadsImages by engine {
            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String) =
                engine.askAboutImage(jpeg, prompt).also { asked += prompt.substringBefore(' ') }
        }
        suspend fun run() =
            read(GatedImages(counted, { true }, ImageAnswers(storage.session(), "reader")), PageMode.RAW, lines)
        val _ = run()
        asked.clear()

        val again = run()

        (again.map { it.lettering } to asked) shouldBe (lettering to retried)
    }

    @Test
    fun `a page read answered garbled is asked for once more`() = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [250, 100, "500, 200]: "x", "translation": "Hola"}]}""",
            """{"regions": [{"box": [250, 100, 500, 200], "text": "ア", "translation": "Hola"}]}""",
            """{"box": [0, 0, 1000, 1000]}""",
        )

        read(engine, PageMode.RAW).single().lettering shouldBe "Hola"
    }

    // The erase grows a raw page's box to its detected text, and the close-up's box only reached past it onto art
    @ParameterizedTest(name = "{0}: close-ups asked {1}")
    @CsvSource("RAW, 0, false", "OVERLAID, 1, true")
    fun `only an overlaid page asks a close-up for its lettering box`(mode: PageMode, asked: Int, boxed: Boolean) =
        runTest {
            val lettering = if (mode == PageMode.RAW) "translation" else "english"
            val engine = object : ReadsImages {
                override val boxes = BoxStyle.XY_1000
                var closeUps = 0

                override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String = when {
                    prompt.startsWith("List every") || prompt.startsWith("On this manga page") ->
                        """{"regions": [{"box": [250, 100, 500, 200], "text": "こんにちは", "$lettering": "HELLO"}]}"""
                    prompt.startsWith("This crop") -> """{"english": "HELLO", "box": [0, 0, 1000, 1000]}""".also {
                        closeUps++
                    }
                    else -> """{"text": "", "translation": ""}"""
                }
            }

            val region = read(engine, mode, lines = listOf(Box(200, 160, 340, 190))).single()

            engine.closeUps shouldBe asked
            (region.letterBox != null) shouldBe boxed
        }

    @Test
    fun `a close-up request that fails fails the page rather than dropping every region's box`() = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [250, 100, 500, 200], "text": "x", "english": "HELLO"}]}""",
            null,
        )

        shouldThrow<TranslationFailure> { read(engine) }
    }

    @Test
    fun `a close-up that cannot be read keeps the region on the first read's box alone`() = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [250, 100, 500, 200], "text": "x", "english": "HELLO"}]}""",
            "Sorry, I can't see any text.",
        )

        val region = read(engine).single()

        region.box shouldBe PageBox(0.25f, 0.1f, 0.5f, 0.2f)
        region.letterBox shouldBe null
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("missedCases")
    fun `a raw page's text the whole read left out is read again beside its nearest region`(
        case: String,
        others: String,
        line: Box,
        missed: String?,
        lettering: List<String>,
    ) = runTest {
        val whole = """{"regions": [{"box": [250, 100, 500, 200], "text": "ア", "translation": "Hola"}$others]}"""
        val answers = listOfNotNull(whole, missed) + List(4) { """{"box": [0, 0, 1000, 1000]}""" }

        val regions = read(Engine(BoxStyle.XY_1000, *answers.toTypedArray()), PageMode.RAW, listOf(line))

        regions.map { it.lettering } shouldBe lettering
    }

    @ParameterizedTest(name = "the column {0}, the page read had: {1}")
    @CsvSource("だ, 行くだ, Hola", "だ, ア, Come on")
    fun `a column of a region's own bubble grows the region's box, its lettering kept only if the read had it`(
        column: String,
        readText: String,
        lettering: String,
    ) = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [250, 100, 500, 200], "text": "$readText", "translation": "Hola"}]}""",
            """{"red": {"text": "$column", "translation": "on"}, "blue": {"text": "行く", "translation": "Come"},""" +
                """ "same_bubble": true, "together": "Come on"}""",
            """{"box": [0, 0, 1000, 1000]}""",
        )

        val region = read(engine, PageMode.RAW, listOf(Box(260, 320, 280, 400))).single()

        // the line, grown by a glyph (20 px) to its block, reaches down to 410 px
        region.box shouldBe PageBox(0.25f, 0.1f, 0.5f, 410f / 1500)
        region.original shouldBe "行く$column"
        region.lettering shouldBe lettering
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "three lines of original | お前なんか/絶対選ばれなぃぞ！/くせーし！ | You're such a jerk! | Damn it!",
            "four lines of original | お前なんか/絶対選ばれ/ないぞ！/くせーし! | Damn it! | Damn it!",
            "the second bubble read as nothing | お前なんか/絶対/くせーし! | Damn it! | ",
        ],
    )
    fun `a region read over two bubbles side by side is read a bubble at a time`(
        case: String,
        original: String,
        english: String,
        second: String?,
    ) = runTest {
        // Real answers for 01.jpg of the evidence: one region for the panel's two bubbles, whose lines do not pair up,
        // and whose columns, 43 px apart at a page glyph of 22 px, are one block of the detector's text
        val whole = """{"regions": [{"box": [461, 278, 950, 469], "text": "${original.replace("/", "\\n")}",""" +
            """ "translation": "You'll never be chosen!\n$english"}]}"""
        val engine = ByQuestion(
            whole,
            """{"text": "お前なんか絶対選ばれなぃぞ！", "translation": "I'd never pick someone like you!"}""",
            """{"text": "${if (second == null) "" else "くせーし！"}", "translation": "${second.orEmpty()}"}""",
        )

        val regions = read(engine, PageMode.RAW, PAGE_01_LINES, Sheet(1000, 1414))

        regions.map { it.lettering } shouldBe listOfNotNull("I'd never pick someone like you!", second)
    }

    @Test
    fun `a split sharing kana with another region out of order stays`() = runTest {
        val engine = ByQuestion(
            """{"regions": [{"box": [250, 100, 500, 200], "text": "ア", "translation": "Hola"},""" +
                """ {"box": [100, 900, 300, 950], "text": "嫌いなものがわかりやすい", "translation": "Easy to tell"}]}""",
            """{"red": {"text": "素直で", "translation": "Honest"}, "blue": {"text": "好きなものや",""" +
                """ "translation": "What she likes"}, "same_bubble": false}""",
        )

        val regions = read(engine, PageMode.RAW, listOf(Box(200, 320, 220, 400)))

        regions.map { it.lettering } shouldBe listOf("What she likes", "Easy to tell", "Honest")
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "its own lines read alone | 来ました/救急車到着です | 200 | 救急車到着です | Ambulance | Ambulance",
            "still read with the line | 来ました/救急車到着です | 200 | 来ました救急車到着です | Here, ambulance | Here! Ambulance",
            "no line under its box | 来ました/救急車到着です |  | 救急車到着です | Ambulance | Here! Ambulance",
            "none of the added text held | 救急車到着です | 200 | 救急車 | Ambulance | Here! Ambulance",
        ],
    )
    fun `a region holding a line read on its own beside it is read again around its own lines`(
        case: String,
        original: String,
        ownTop: Int?,
        text: String,
        translation: String,
        lettering: String,
    ) = runTest {
        // The region at 180..360 x 150..300 px, its own line inside it where there is one; the added line far right
        val engine = ByQuestion(
            """{"regions": [{"box": [250, 100, 500, 200], "text": "${original.replace("/", "\\n")}",""" +
                """ "translation": "Here! Ambulance"}]}""",
            """{"red": {"text": "来ました", "translation": "Here!"}, "blue": {"text": "", "translation": ""},""" +
                """ "same_bubble": false}""",
            """{"text": "$text", "translation": "$translation"}""",
        )
        val lines = listOfNotNull(ownTop?.let { Box(200, it, 220, it + 60) }, Box(520, 160, 540, 260))

        val regions = read(engine, PageMode.RAW, lines)

        regions.map { it.lettering } shouldBe listOf(lettering, "Here!")
    }

    @Test
    fun `a line its box clips under the added block stays out of the re-read crop`() = runTest {
        // The added column, tall enough that the box's corner over it leaves the block missed, reaches into the box
        val engine = ByQuestion(
            """{"regions": [{"box": [250, 100, 500, 200], "text": "来ました\n救急車到着です",""" +
                """ "translation": "Here! Ambulance"}]}""",
            """{"red": {"text": "来ました", "translation": "Here!"}, "blue": {"text": "", "translation": ""},""" +
                """ "same_bubble": false}""",
            """{"text": "救急車到着です", "translation": "Ambulance"}""",
        )
        val own = Box(200, 200, 220, 260)

        val regions = read(engine, PageMode.RAW, listOf(own, Box(355, 160, 375, 560)))

        regions.first().box shouldBe own.onPage(720, 1500)
    }

    @Test
    fun `a raw page's region another overlapping region already holds goes`() = runTest {
        val engine = ByQuestion(
            """{"regions": [{"box": [250, 100, 500, 200], "text": "私の家も", "translation": "My home"},""" +
                """ {"box": [260, 110, 490, 190], "text": "私の家も", "translation": "My house"}]}""",
        )

        val regions = read(engine, PageMode.RAW)

        regions.map { it.lettering } shouldBe listOf("My home")
    }

    @Test
    fun `of two splits that repeat each other only the first goes`() = runTest {
        // A at 180..360 px across and C at 360..540, a missed line below each
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [250, 100, 500, 200], "text": "ア", "translation": "Hola"},""" +
                """ {"box": [500, 100, 750, 200], "text": "イ", "translation": "Hey"}]}""",
            "$PAIR, \"same_bubble\": false}",
            """{"red": {"text": "よ", "translation": "now"}, "blue": {"text": "行く", "translation": "Go"},""" +
                """ "same_bubble": false}""",
            *Array(4) { """{"box": [0, 0, 1000, 1000]}""" },
        )
        val lines = listOf(Box(200, 320, 220, 400), Box(450, 320, 470, 400))

        val regions = read(engine, PageMode.RAW, lines)

        regions.map { it.lettering } shouldBe listOf("Go", "on", "now")
    }

    companion object {
        // The text detector's lines on 01.jpg of the evidence
        private val PAGE_01_LINES = listOf(
            Box(830, 87, 843, 157), Box(382, 183, 404, 304), Box(92, 218, 113, 304), Box(395, 404, 418, 513),
            Box(357, 407, 378, 541), Box(668, 409, 685, 507), Box(693, 408, 709, 489), Box(718, 410, 733, 513),
            Box(750, 477, 760, 495), Box(608, 483, 625, 577), Box(117, 613, 146, 621), Box(809, 749, 841, 1008),
            Box(866, 750, 894, 1004), Box(64, 799, 100, 973), Box(128, 800, 164, 998), Box(191, 804, 225, 997),
            Box(827, 1013, 842, 1024), Box(272, 1210, 410, 1247), Box(564, 1214, 715, 1251), Box(295, 1262, 369, 1294),
            Box(596, 1266, 684, 1295),
        )

        // The whole read's region A sits at 180..360 x 150..300 px; B, where present, far off at the bottom
        private val inside = Box(200, 160, 220, 260)
        private val far = Box(500, 1000, 520, 1100)
        private val below = Box(260, 320, 280, 400)
        private const val B = """, {"box": [100, 900, 300, 950], "text": "行く", "translation": "Go"}"""
        private const val PAIR = """{"red": {"text": "だ", "translation": "on"},""" +
            """ "blue": {"text": "行く", "translation": "Come"}"""

        @JvmStatic
        fun blankRereads() = listOf(
            Arguments.of(
                "a region read again alone",
                emptyList<Box>(),
                """{"regions": [{"box": [250, 100, 500, 200], "text": "お前", "translation": ""}]}""",
                """{"text": "お前", "translation": ""}""",
                """{"text": "お前", "translation": "You"}""",
                listOf("You"),
                listOf("Read"),
            ),
            Arguments.of(
                "text the whole read left out",
                listOf(far),
                """{"regions": [{"box": [250, 100, 500, 200], "text": "ア", "translation": "Hola"}]}""",
                """{"text": "ダメ", "translation": ""}""",
                """{"text": "ダメ", "translation": "No"}""",
                listOf("Hola", "No"),
                listOf("Read"),
            ),
            Arguments.of(
                "text the whole read left out beside a region",
                listOf(below),
                """{"regions": [{"box": [250, 100, 500, 200], "text": "ア", "translation": "Hola"}]}""",
                """{"red": {"text": "だ", "translation": ""}, "blue": {"text": "行く", "translation": "Come"}}""",
                "$PAIR, \"same_bubble\": false}",
                listOf("Come", "on"),
                listOf("This"),
            ),
            Arguments.of(
                "a stray box whose crop read its text with no English",
                listOf(far),
                """{"regions": [{"box": [690, 660, 730, 740], "text": "思うんだ", "translation": "I think"},""" +
                    """ {"box": [250, 100, 500, 200], "text": "うん", "translation": "Yeah"}]}""",
                """{"text": "うん", "translation": ""}""",
                """{"text": "うん", "translation": "Yeah"}""",
                listOf("I think", "Yeah"),
                listOf("Read"),
            ),
        )

        @JvmStatic
        fun missedCases() = listOf(
            // An answer that would split A, were the line asked about
            Arguments.of("inside A, not asked about", "", inside, "$PAIR, \"same_bubble\": false}", listOf("Hola")),
            Arguments.of(
                "far from every region, added",
                "",
                far,
                """{"text": "ダメ", "translation": "No"}""",
                listOf("Hola", "No"),
            ),
            Arguments.of(
                "a sign in Latin letters, left as drawn",
                "",
                far,
                """{"text": "EXIT", "translation": "EXIT"}""",
                listOf("Hola"),
            ),
            Arguments.of(
                "a sentence run across two bubbles, split",
                "",
                below,
                "$PAIR, \"same_bubble\": false}",
                listOf("Come", "on"),
            ),
            Arguments.of(
                "a split handing A another bubble's text, A dropped",
                B,
                below,
                "$PAIR, \"same_bubble\": false}",
                listOf("Go", "on"),
            ),
        )
    }

    /** A raw page with a sign of [sign] and a bubble; the crop question about the sign answered [answer]. */
    private class Signed(private val sign: String, private val answer: String) : ReadsImages {
        override val boxes = BoxStyle.XY_1000
        var asked = 0

        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String = when {
            prompt.startsWith("List every") || prompt.startsWith("On this manga page") ->
                """{"regions": [{"box": [100, 100, 400, 200], "text": "$sign", """ +
                    """"translation": "Demon Hall", "english": "Demon Hall"}, """ +
                    """{"box": [600, 600, 900, 800], "text": "こんにちは", "translation": "Hello", "english": "Hello"}]}"""
            prompt.contains("part of the drawing") -> answer.also { asked++ }
            prompt.startsWith("Read the Japanese") || prompt.contains("a red box and a blue box") ->
                """{"text": "", "translation": ""}"""
            else -> """{"box": [0, 0, 1000, 1000]}"""
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        sign answered drawing                 | 天魔殿 | 40 | RAW      | '{"drawing": true}'  | 1 | true
        sign answered not drawing             | 天魔殿 | 40 | RAW      | '{"drawing": false}' | 1 | false
        answer that cannot be read            | 天魔殿 | 40 | RAW      | 'not json'           | 1 | false
        two characters, a sound more often    | 魔殿   | 40 | RAW      | '{"drawing": true}'  | 0 | false
        glyphs near the page's own            | 天魔殿 | 12 | RAW      | '{"drawing": true}'  | 0 | false
        an overlaid page is never asked       | 天魔殿 | 40 | OVERLAID | '{"drawing": true}'  | 0 | false""",
    )
    fun `big lettering of three characters or more on a raw page is asked whether it is drawn into the scene`(
        case: String,
        sign: String,
        glyph: Int,
        mode: PageMode,
        answer: String,
        asked: Int,
        drawing: Boolean,
    ) = runTest {
        val engine = Signed(sign, answer)
        // The sign's line in its box, the bubble's many small ones in its own: the page's glyph is the small one
        val lines = listOf(Box(80, 160, 80 + glyph, 290)) +
            (0 until 6).map { Box(440 + 30 * it, 910, 452 + 30 * it, 1150) } +
            // Small lines straight below the sign, outside its box though across its width
            (0 until 3).map { Box(90 + 30 * it, 400, 102 + 30 * it, 640) }
        val regions = read(engine, mode, lines)
        engine.asked shouldBe asked
        regions.single { it.lettering == "Demon Hall" }.drawing shouldBe drawing
        regions.single { it.lettering == "Hello" }.drawing shouldBe false
    }
}
