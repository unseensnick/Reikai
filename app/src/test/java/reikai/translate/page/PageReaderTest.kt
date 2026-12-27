@file:OptIn(EngineTransport::class)

package reikai.translate.page

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.library.StoredType
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.TranslationCacheRepository
import reikai.translate.PaidRequests
import reikai.translate.SpendGate
import reikai.translate.TranslationStorage
import reikai.translate.engine.BoxStyle
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.LearnedName
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.page.image.Box
import reikai.translate.page.image.Paper
import reikai.translate.page.image.TextBlock
import kotlin.math.abs

class PageReaderTest {

    /** Answers each question in turn; a null answer is a request that failed. */
    private class Engine(override val boxes: BoxStyle, vararg answers: String?) : ReadsImages {
        private val left = ArrayDeque(answers.toList())

        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String =
            left.removeFirst() ?: throw TranslationFailure("HTTP 429", ErrorCode.RATE_LIMITED)
    }

    /** Answers the numbered page read with [page], and each block read again alone in turn from [rereads]. */
    private class Numbered(private val page: String, vararg rereads: String) : ReadsImages {
        override val boxes = BoxStyle.XY_1000
        private val left = ArrayDeque(rereads.toList())
        var readAgain = 0

        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String =
            if (prompt.startsWith("This manga page has numbered")) {
                page
            } else {
                readAgain++
                val reply = left.removeFirstOrNull() ?: """{"text": "", "translation": ""}"""
                if (reply.startsWith("!")) throw TranslationFailure(reply, ErrorCode.valueOf(reply.drop(1)))
                reply
            }
    }

    /** [inner], noting for each question asked after the page read whether its rule would keep a garbled reply. */
    private class Ruled(private val inner: ReadsImages) : ImageQuestions {
        override val boxes = inner.boxes
        val keepsGarbled = mutableListOf<Boolean>()

        override suspend fun <T : Any> readAboutImage(jpeg: ByteArray, prompt: String, read: (String) -> T?): T? {
            if (!prompt.startsWith("This manga page has numbered")) keepsGarbled += read("{") != null
            return read(inner.askAboutImage(jpeg, prompt))
        }

        override fun whyUnanswered(jpeg: ByteArray, prompt: String) = inner.questions().whyUnanswered(jpeg, prompt)
    }

    /** Answers every question with [answer], keeping each prompt it was asked. */
    private class Asked(private val answer: String) : ReadsImages {
        override val boxes = BoxStyle.XY_1000
        val prompts = mutableListOf<String>()

        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String {
            prompts += prompt
            return answer
        }
    }

    /** A page, 720 x 1500 unless said; a part is encoded at the long side asked for, its bytes naming the crop. */
    private class Sheet(override val width: Int = 720, override val height: Int = 1500) : PageImage {

        var numberedAt: Pair<Int, Int>? = null

        override fun whole(maxSide: Int, maxPixels: Int) = EncodedImage(ByteArray(0), width, height)

        override fun numbered(boxes: List<Box>, maxSide: Int, maxPixels: Int): EncodedImage {
            numberedAt = maxSide to maxPixels
            return EncodedImage(ByteArray(0), width, height)
        }

        override fun part(
            left: Int,
            top: Int,
            right: Int,
            bottom: Int,
            longSide: Int,
            outlines: List<Box>,
        ): EncodedImage {
            val scale = longSide.toFloat() / maxOf(right - left, bottom - top)
            // Named by the crop, so the answers kept for two crops are two
            val bytes = "$left,$top,$right,$bottom".encodeToByteArray()
            return EncodedImage(bytes, ((right - left) * scale).toInt(), ((bottom - top) * scale).toInt())
        }
    }

    private suspend fun read(
        engine: ReadsImages,
        mode: PageMode = PageMode.OVERLAID,
        lines: List<Box> = emptyList(),
        page: PageImage = Sheet(),
        from: String = "ja",
        blocks: List<TextBlock> = emptyList(),
        instructions: String = "",
        bubbles: List<Box> = emptyList(),
    ) = read(engine.questions(), mode, lines, page, from, blocks, instructions, bubbles)

    private suspend fun read(
        engine: ImageQuestions,
        mode: PageMode = PageMode.OVERLAID,
        lines: List<Box> = emptyList(),
        page: PageImage = Sheet(),
        from: String = "ja",
        blocks: List<TextBlock> = emptyList(),
        instructions: String = "",
        bubbles: List<Box> = emptyList(),
    ) = PageReader(engine, {
        lines
    }, { blocks }, to = "es", instructions = instructions, bubbles = bubbles).read(page, mode, from, "Spanish")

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
    // A reply giving either box's English in another script than the target's is refused whole, as any region's is
    @ParameterizedTest(name = "original under the note {0}, red {1}, blue {2}: {3}")
    @CsvSource(
        "true, NOTE., BUBBLE., BUBBLE.|NOTE.",
        "false, NOTE., BUBBLE., BUBBLE. NOTE.",
        "true, ノート。, BUBBLE., BUBBLE. NOTE.",
        "true, NOTE., バブル。, BUBBLE. NOTE.",
    )
    fun `a note beside a bubble on an overlaid page is read apart, unless it has no original to clean`(
        original: Boolean,
        red: String,
        blue: String,
        lettered: String,
    ) = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [250, 100, 500, 200], "text": "x", "english": "BUBBLE. NOTE."}]}""",
            """{"english": "BUBBLE.", "box": [0, 0, 500, 500]}""",
            """{"red": {"english": "$red", "original": $original}, "blue": {"english": "$blue"}}""",
        )

        val regions = read(engine, lines = listOf(Box(200, 280, 440, 310), Box(380, 320, 440, 400)))

        regions.joinToString("|") { it.lettering } shouldBe lettered
    }

    // On a real page the model boxed "...Huh?" beside its balloon, and the balloon's own text was then read as a note
    @ParameterizedTest(name = "the bubble read as {0}, beside it {1}, in its own box {2}: {3}")
    @CsvSource(
        "...Huh?, ...Huh?, '', ...Huh?, true",
        "...Huh?, HUH?, '', ...Huh?, true",
        "...Huh?, What?, '', ...Huh?|What?, false",
        "...Huh?, ...Huh?, ...Huh?, ...Huh?|...Huh?, false",
        "..., ..., '', ...|..., false",
    )
    fun `one line boxed beside its place is lettered once, over both boxes`(
        english: String,
        red: String,
        blue: String,
        lettered: String,
        over: Boolean,
    ) = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [250, 100, 500, 200], "text": "x", "english": "$english"}]}""",
            """{"english": "$english", "box": [0, 0, 500, 500]}""",
            """{"red": {"english": "$red", "original": true}, "blue": {"english": "$blue"}}""",
        )
        val note = Box(380, 320, 440, 400)

        val regions = read(engine, lines = listOf(Box(200, 280, 440, 310), note))

        regions.joinToString("|") { it.lettering } shouldBe lettered
        listOf(regions.first().box, regions.first().letterBox!!)
            .all { it.inPixels(720, 1500).holds(410, 390) } shouldBe over
    }

    // Joined over other text, that would be erased with it and lettered by nothing
    @ParameterizedTest(name = "{0}: joined {3}")
    @CsvSource(
        "nothing between, 380, , true",
        "clean English in the corner, 380, 300, false",
        "clean English grazing the bubble, 380, 262, false",
        "a balloon of its own further off, 480, , false",
    )
    fun `one line in two boxes is joined only close by, with nothing between`(
        case: String,
        note: Int,
        corner: Int?,
        joined: Boolean,
    ) = runTest {
        val clean = """{"red": {"english": "Yes.", "original": false}, "blue": {"english": ""}}"""
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [250, 100, 500, 200], "text": "x", "english": "Huh?"}]}""",
            """{"english": "Huh?", "box": [0, 0, 500, 500]}""",
            *listOfNotNull(clean.takeIf { corner != null }, SAME_LINE).toTypedArray(),
        )
        val lines = listOf(Box(200, 200, 340, 240), Box(note, 200, note + 60, 290)) +
            listOfNotNull(corner?.let { Box(it, 95, 440, 130) })

        read(engine, lines = lines).size shouldBe if (joined) 1 else 2
    }

    // Asked by another crop, a later block's answer would be paid for again
    @Test
    fun `a line joined to its bubble changes nothing asked about the next block`() = runTest {
        suspend fun asked(first: String): List<String> {
            val crops = mutableListOf<String>()
            val answers = ArrayDeque(
                listOf(
                    """{"regions": [{"box": [250, 100, 500, 200], "text": "x", "english": "Huh?"}]}""",
                    """{"english": "Huh?", "box": [0, 0, 500, 500]}""",
                    first,
                    """{"red": {"english": "Go.", "original": true}, "blue": {"english": "Huh?"}}""",
                ),
            )
            val engine = object : ReadsImages {
                override val boxes = BoxStyle.XY_1000

                override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String {
                    crops += jpeg.decodeToString()
                    return answers.removeFirst()
                }
            }
            read(engine, lines = listOf(Box(200, 200, 340, 240), Box(380, 160, 440, 240), Box(200, 420, 340, 460)))
            return crops
        }

        val crops = asked(SAME_LINE)

        crops.size shouldBe 4
        crops shouldBe asked("""{"red": {"english": "What?", "original": true}, "blue": {"english": "Huh?"}}""")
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

    @Test
    fun `a close-up request that fails keeps the region on the first read's box, its page asked again`() = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [250, 100, 500, 200], "text": "x", "english": "HELLO"}]}""",
            null,
        )

        val reader = PageReader(engine.questions(), { emptyList() }, { emptyList() }, to = "es")

        reader.read(Sheet(), PageMode.OVERLAID, "ja", "Spanish").map { it.lettering to it.letterBox } shouldBe
            listOf("HELLO" to null)
        reader.second.cutOff?.code shouldBe ErrorCode.RATE_LIMITED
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

    // A and B stacked at the left, 20 px apart, C apart at the right; D below B, so the box round A and D takes in B.
    // Each block is one line 100 px across, so a partner with no text joins within 200 px
    @ParameterizedTest(name = "{0}")
    @MethodSource("numberedCases")
    fun `a raw page's numbered blocks become its regions as answered`(
        case: String,
        from: String,
        answers: String,
        regions: String,
    ) = runTest {
        val engine = Numbered("""{"boxes": [$answers]}""")

        val read = read(engine, PageMode.RAW, from = from, blocks = BLOCKS)

        read.joinToString { "${it.lettering}@${named(it.box)}" } shouldBe regions
    }

    // In two bubbles, A and B's join is refused and each is read alone, A answering ア and B イ
    @ParameterizedTest(name = "{0}")
    @MethodSource("kindCases")
    fun `a raw page's region carries the kind the numbered read answered it as`(
        case: String,
        twoBubbles: Boolean,
        answers: String,
        kinds: String,
    ) = runTest {
        val engine = Numbered(
            """{"boxes": [$answers]}""",
            """{"text": "ア", "translation": "Hola"}""",
            """{"text": "イ", "translation": "Hey"}""",
        )
        val blocks = if (twoBubbles) {
            listOf(TextBlock(A, listOf(A), Box(50, 50, 250, 310)), TextBlock(B, listOf(B), Box(50, 300, 250, 600)))
        } else {
            BLOCKS
        }

        val read = read(engine, PageMode.RAW, blocks = blocks)

        read.joinToString { "${it.kind}" } shouldBe kinds
    }

    // Blocks A and B take x 100 to 200 and y 100 to 500 of the 720 x 1500 page; an outside box in 0-1000 of it. Read
    // again alone, the outside text answers No
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        apart from every block          | [500, 600, 700, 700] | ダメ | Nope | Hola, Nope
        over a block                    | [150, 100, 250, 200] | ア   | Hi   | Hola
        left untranslated, read again   | [500, 600, 700, 700] | ダメ | ''   | Hola, No
        copied back, read again         | [500, 600, 700, 700] | ダメ | ダメ | Hola, No
        its original left in, read again | [500, 600, 700, 700] | ダメ | Noダメ | Hola, No
        a stretch of art with no text   | [0, 600, 1000, 900]  | ''   | ''   | Hola
        no original on an original page | [500, 600, 700, 700] | !!   | !!   | Hola""",
    )
    fun `text the numbered read lists outside every block is a region of its own only apart from them`(
        case: String,
        box: String,
        text: String,
        translation: String,
        lettering: String,
    ) = runTest {
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "ア", "translation": "Hola"}], """ +
                """"outside": [{"box": $box, "text": "$text", "translation": "$translation"}]}""",
            """{"text": "ダメ", "translation": "No"}""",
        )

        val read = read(engine, PageMode.RAW, blocks = BLOCKS.take(2))

        read.joinToString { it.lettering } shouldBe lettering
    }

    // A series' logo the detector found no block on, listed outside them (광마 퇴치 on a murim chapter's first page)
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "a sign, sign, 광마퇴치, false, true, SIGN",
        "a sign in a detected bubble, sign, 광마퇴치, true, false, SIGN",
        "a sign of two characters, sign, 광마, false, false, SIGN",
        "a sound effect, sfx, 광마퇴치, false, false, SFX",
        "no kind given, '', 광마퇴치, false, false, ",
    )
    fun `a sign listed outside every block is drawn lettering, any other kind or one in a bubble is lettered`(
        case: String,
        kind: String,
        text: String,
        inBubble: Boolean,
        drawing: Boolean,
        expected: RegionKind?,
    ) = runTest {
        val engine = object : ReadsImages {
            override val boxes = BoxStyle.XY_1000

            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String =
                if (prompt.startsWith("This manga page has numbered")) {
                    """{"boxes": [], "outside": [{"box": [100, 300, 900, 700], "kind": "$kind", """ +
                        """"text": "$text", "translation": "Defeat"}]}"""
                } else {
                    """{"text": "$text", "translation": "Defeat"}"""
                }
        }

        // The block off a bubble, so the read alone a bubble no answer read takes does not add a region
        val read = read(
            engine,
            PageMode.RAW,
            from = "ko",
            blocks = BLOCKS.take(1).map {
                it.copy(bubble = null)
            },
            bubbles = listOf(Box(50, 420, 680, 1080)).filter { inBubble },
        ).single()

        read.drawing shouldBe drawing
        read.kind shouldBe expected
    }

    // Block A answered ア; outside it, a near copy of a block's text or a text that reads as nothing alone from its box
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        the same text listed again       | アイウエオカキ | アイウエオカキ | ダメ | Hola
        a near copy, nothing alone       | アイウエオカキ | アイウエオカク | ''   | Hola
        a line one character apart, ja   | 第101号室です  | 第102号室です  | 第102号室です | Hola, Nope
        a line one character apart, zh   | 我可以相信你   | 我不可以相信你 | 我不可以相信你 | Hola, Nope
        a line one character apart, ko   | 나는 할 수 있다 | 나는 할 수 없다 | 나는 할 수 없다 | Hola, Nope
        an invented text, nothing alone  | ア             | ダメ           | ''   | Hola
        a real text, read alone          | ア             | ダメ           | ダメ | Hola, Nope
        a close read that cannot be read | ア             | ダメ           | {    | Hola, Nope
        a short text drawn twice         | アイ           | アイ           | ダメ | Hola, Nope
        a real text, alone only marks    | ア             | ハーッ         | ーー! | Hola
        long marks, alone long marks     | ア             | ーー!          | ーー! | Hola, Nope
        long marks, nothing alone        | ア             | ーー!          | ''   | Hola""",
    )
    fun `text listed outside the blocks goes where it repeats a block or reads as nothing alone`(
        case: String,
        boxed: String,
        outside: String,
        alone: String,
        lettering: String,
    ) = runTest {
        val reply = if (alone == "{") "{" else """{"text": "$alone", "translation": "No"}"""
        // A block's long text is first asked for its whole box, twice, which this reply gives none of
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "$boxed", "translation": "Hola"}], """ +
                """"outside": [{"box": [500, 600, 700, 700], "text": "$outside", "translation": "Nope"}]}""",
            reply,
            reply,
            reply,
        )

        val read = read(engine, PageMode.RAW, blocks = BLOCKS.take(1))

        read.joinToString { it.lettering } shouldBe lettering
    }

    // A zigzag of annoyance the page read took for laughter came back in kana
    @ParameterizedTest(name = "{0}: {1} read alone as {2}")
    @CsvSource(
        "a squiggle, sfx, ㅋㅋㅋ, ンン, false, Hola",
        "a sound effect in the page's script, sfx, ㅋㅋㅋ, 투덜, false, 'Hola, Nope'",
        "a sound effect in Han, sfx, ㅋㅋㅋ, 嗡嗡, false, 'Hola, Nope'",
        "a sound effect in kana both times, sfx, ゴゴ, ドド, false, 'Hola, Nope'",
        "a sound effect first read as Han, sfx, 轟, ゴゴ, false, 'Hola, Nope'",
        "a sound effect first read as marks, sfx, ーー, ゴゴ, false, 'Hola, Nope'",
        "a short line, speech, ㅋㅋㅋ, ンン, false, 'Hola, Nope'",
        "a short caption, caption, ㅋㅋㅋ, ンン, false, 'Hola, Nope'",
        "a line of its own, sfx, 부럽지않니, ンン, false, 'Hola, Nope'",
        "in a bubble, sfx, ㅋㅋㅋ, ンン, true, 'Hola, Nope'",
    )
    fun `a few characters listed over the art go where they read alone in a script the page never writes`(
        case: String,
        kind: String,
        outside: String,
        alone: String,
        inBubble: Boolean,
        lettering: String,
    ) = runTest {
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "가나다라", "translation": "Hola"}], """ +
                """"outside": [{"box": [500, 600, 700, 700], "kind": "$kind", "text": "$outside", """ +
                """"translation": "Nope"}]}""",
            *Array(3) { """{"text": "$alone", "translation": "Mm"}""" },
        )

        val read = read(
            engine,
            PageMode.RAW,
            from = "ko",
            blocks = BLOCKS.take(1),
            bubbles = if (inBubble) listOf(Box(340, 850, 530, 1100)) else emptyList(),
        )

        read.joinToString { it.lettering } shouldBe lettering
    }

    @Test
    fun `text outside the blocks read alone once is not asked the same again`() = runTest {
        // Left untranslated by the page read; read alone it finds the text but gives no translation either
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "ア", "translation": "Hola"}], """ +
                """"outside": [{"box": [500, 600, 700, 700], "text": "ダメ", "translation": ""}]}""",
            """{"text": "ダメ", "translation": ""}""",
        )

        read(engine, PageMode.RAW, blocks = BLOCKS.take(1))

        engine.readAgain shouldBe 1
    }

    // Eleven texts outside the blocks, the three smallest listed first: a sign, which a check would also box whole, one
    // a blank block then reads as its own, and one left untranslated, which would keep the page from ever being drawn.
    // Every check finds nothing, so what it checked goes
    @Test
    fun `past the cap the smallest texts outside the blocks keep the page's answer and cost nothing`() = runTest {
        val small = listOf(
            """{"box": [500, 10, 510, 20], "kind": "sign", "text": "天魔殿", "translation": "Demon Hall"}""",
            """{"box": [500, 30, 510, 40], "kind": "speech", "text": "ちいさいこえ", "translation": "Small"}""",
            """{"box": [500, 50, 510, 60], "kind": "speech", "text": "うしろのひと", "translation": ""}""",
        )
        val large = (0 until 8).map {
            """{"box": [500, ${100 * it + 100}, 600, ${100 * it + 150}], "text": "ダメ$it", "translation": "No"}"""
        }
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "ア", "translation": "Hola"}, {"n": 2, "text": "", "translation": ""}], """ +
                """"outside": [${(small + large).joinToString()}]}""",
            *Array(8) { """{"text": "", "translation": ""}""" },
            """{"text": "ちいさいこえ", "translation": "Whisper"}""",
        )

        val read = read(engine, PageMode.RAW, blocks = BLOCKS.take(2))

        read.map { it.lettering } shouldBe listOf("Hola", "Whisper", "Demon Hall", "Small")
        engine.readAgain shouldBe 9
    }

    // Two blocks answered as one caption, each read alone, the second left untranslated; a third, answered blank, then
    // reads as that caption too, so both come round to be read alone again
    @Test
    fun `an engine that charges is asked once about a copy read alone, however often its text comes round`() = runTest {
        val caption = "懇請大家持續給予支持"
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "$caption", "translation": "Please"}, """ +
                """{"n": 2, "text": "$caption", "translation": "Please"}, {"n": 3, "text": "", "translation": ""}]}""",
            """{"text": "$caption", "translation": "One"}""",
            """{"text": "$caption", "translation": ""}""",
            """{"text": "$caption", "translation": "Three"}""",
        )
        val storage = TranslationStorage(MemoryTranslationCache(), mockk(relaxed = true), NoPendingCarries)
        val answers = ImageAnswers(
            storage.session(),
            IMAGE_CHAPTER,
            "en",
            Long.MAX_VALUE,
            "reader",
            null,
            PaidRequests(),
            answeredUnder = { true },
            mayAskAgain = { false },
        )

        val read = read(
            GatedImages(engine, SpendGate({ true }) { true }, answers),
            PageMode.RAW,
            from = "zh",
            blocks = listOf(Box(100, 100, 300, 300), Box(400, 400, 700, 600), Box(100, 800, 300, 1000))
                .map { TextBlock(it, listOf(it.copy(bottom = it.top + 20))) },
        )

        read.map { it.lettering } shouldBe listOf("One", "Please", "Three")
        engine.readAgain shouldBe 3
    }

    // A caption block (200 px square unless said) of one 200 by 20 px line, answered 懇請大家持續給予支持 (ten
    // characters, 2,000 px² needed at 20 px), and a block elsewhere answered as the second text, in the box given, its
    // one line as wide and that tall. Where both could hold a near copy, each is read alone, the caption first, and
    // answered as given (blank, or 快點, a sound effect). A region whose box holds little of its text is also asked for
    // a box round all of it, right after its own read, which comes back as none
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        a copy in a box far too short for it | 懇請大家持續給予支持 | 400, 400, 460, 420 | 100, 100, 300, 300 | 20 | '' | Please | 0
        a line one character apart in a box too short | 懇請大家持續給予支援 | 400, 400, 460, 420 | 100, 100, 300, 300 | 20 | 懇請大家持續給予支援 | Please, Please | 2
        a copy read alone as the same line | 懇請大家持續給予支持 | 400, 400, 800, 440 | 100, 100, 300, 300 | 40 | 懇請大家持續給予支持 | Please, Please | 2
        a copy read alone as nothing | 懇請大家持續給予支持 | 400, 400, 800, 440 | 100, 100, 300, 300 | 40 | '' | Please | 2
        a copy read alone as its own text | 懇請大家持續給予支持 | 400, 400, 800, 440 | 100, 100, 300, 300 | 40 | 快點 | Please, Hurry | 2
        another text | 大家加油大家加油 | 400, 400, 800, 440 | 100, 100, 300, 300 | 40 | '' | Please, Go | 0
        another text in a short box | 大家加油大家加油 | 400, 400, 460, 420 | 100, 100, 300, 300 | 20 | '' | Please, Go | 1
        both short, neither holds it | 懇請大家持續給予支持 | 400, 400, 460, 420 | 100, 100, 180, 120 | 20 | 懇請大家持續給予支持 | Please, Please | 4
        a copy too short to be one | 懇請 | 400, 400, 460, 420 | 100, 100, 300, 300 | 20 | '' | Please, Go | 1""",
    )
    fun `a block answered with another region's text is no region, or reads its own alone`(
        case: String,
        second: String,
        box: String,
        first: String,
        line: Int,
        alone: String,
        lettering: String,
        asked: Int,
    ) = runTest {
        fun boxOf(text: String) = text.split(",").map { it.trim().toInt() }.let { (l, t, r, b) -> Box(l, t, r, b) }
        fun reading(
            text: String,
        ) = """{"text": "$text", "translation": "${if (text.startsWith("快")) "Hurry" else "Please"}"}"""
        val caption = boxOf(first)
        val other = boxOf(box)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "懇請大家持續給予支持", "translation": "Please"}, """ +
                """{"n": 2, "text": "$second", "translation": "${if (second.startsWith(
                        "懇請大",
                    )
                ) {
                    "Please"
                } else {
                    "Go"
                }}"}]}""",
            *listOfNotNull(
                reading("懇請大家持續給予支持"),
                // A short caption is asked for its whole box before the copy is read alone
                "{}".takeIf { caption.area < 2_000 },
                reading(alone),
            ).toTypedArray(),
        )
        val copyLine = Box(other.left, other.top, other.right, other.top + line)
        val blocks = listOf(TextBlock(caption, listOf(Box(100, 100, 300, 120))), TextBlock(other, listOf(copyLine)))

        val read = read(engine, PageMode.RAW, from = "zh", blocks = blocks)

        (read.joinToString { it.lettering } to engine.readAgain) shouldBe (lettering to asked)
    }

    // A large title and a stroke of it boxed too small to hold it, answered a character apart. Only the stroke is read
    // alone, and its region, where it stays, asked for a box round all of its text
    @ParameterizedTest(name = "the title {0}, the stroke alone {1}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        first  | ''               | Title         | 1
        second | ''               | Title         | 1
        first  | 攜手同心共渡難問 | Title, Alone  | 2
        second | 攜手同心共渡難問 | Alone, Title  | 2
        first  | {                | Title, Stroke | 2
        second | {                | Stroke, Title | 2""",
    )
    fun `a title keeps its answer where a box too short for it is answered a character apart`(
        at: String,
        alone: String,
        lettering: String,
        asked: Int,
    ) = runTest {
        val title = Triple(Box(100, 100, 500, 300), "攜手同心共渡難關", "Title")
        val stroke = Triple(Box(100, 600, 120, 620), "攜手同心共渡難問", "Stroke")
        val both = if (at == "first") listOf(title, stroke) else listOf(stroke, title)
        val boxes = both.mapIndexed { i, (_, text, english) ->
            """{"n": ${i + 1}, "text": "$text", "translation": "$english"}"""
        }
        val engine = Numbered(
            """{"boxes": [${boxes.joinToString()}]}""",
            if (alone == "{") alone else """{"text": "$alone", "translation": "Alone"}""",
        )

        val read = read(
            engine,
            PageMode.RAW,
            from = "zh",
            blocks = both.map { (box) -> TextBlock(box, listOf(box.copy(bottom = box.top + minOf(box.height, 40)))) },
        )

        (read.joinToString { it.lettering } to engine.readAgain) shouldBe (lettering to asked)
    }

    // Each box could hold it, so each is read alone, the second as nothing
    // A second with no English, left untranslated by its own read, says nothing in the first one's place
    @ParameterizedTest(name = "the second in a bubble {0} as {4}, the first read alone as {1}, the second as {3}")
    @CsvSource(
        "false, -, One, -, Two",
        "true, -, Two, -, Two",
        "false, 懇請大家快點來, Alone, -, Two",
        "false, 快點來, 'Alone, Two', -, Two",
        "false, -, One, ?懇請大家持續給予支持, ''",
    )
    fun `a text answered for two boxes that read alone hold nothing is lettered once, in a bubble before on the art`(
        inBubble: Boolean,
        first: String,
        lettering: String,
        second: String,
        secondEnglish: String,
    ) = runTest {
        val boxes = listOf(Box(100, 100, 300, 300), Box(400, 400, 800, 440))
        val answers = listOf("One", secondEnglish).mapIndexed { i, english ->
            """{"n": ${i + 1}, "text": "懇請大家持續給予支持", "translation": "$english"}"""
        }
        val page = """{"boxes": [${answers.joinToString()}]}"""

        val read = read(
            Numbered(page, alone(first, "Alone"), alone(second, "")),
            PageMode.RAW,
            from = "zh",
            blocks = boxes.mapIndexed { i, it ->
                TextBlock(it, listOf(it.copy(bottom = it.top + 20)), bubble = it.takeIf { inBubble && i == 1 })
            },
        )

        read.map { it.lettering }.filter(String::isNotEmpty).joinToString() shouldBe lettering
    }

    // A run the text shares with a line of its own elsewhere on the page is no evidence that line says it
    @ParameterizedTest(name = "the other line in a bubble {0}")
    @CsvSource("true", "false")
    fun `a text two boxes were answered with stays though another line shares a run with it`(
        inBubble: Boolean,
    ) = runTest {
        val texts = listOf("懇請大家持續給予支持" to "One", "懇請大家持續給予支持" to "Two", "大家持續努力" to "Three")
        val answers = texts.mapIndexed { i, (text, english) ->
            """{"n": ${i + 1}, "kind": "speech", "text": "$text", "translation": "$english"}"""
        }
        val boxes = listOf(Box(100, 100, 300, 300), Box(400, 400, 800, 440), Box(100, 800, 300, 1000))

        val read = read(
            Numbered("""{"boxes": [${answers.joinToString()}]}"""),
            PageMode.RAW,
            from = "zh",
            blocks = boxes.mapIndexed { i, it ->
                TextBlock(it, listOf(it.copy(bottom = it.top + 20)), bubble = it.takeIf { inBubble && i == 2 })
            },
        )

        read.map { it.lettering } shouldBe listOf("One", "Three")
    }

    // The first box's text is read alone in the second, answered blank, whole or in part; then the first reads as nothing
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        the other box says all of it  | アアアアイイイイ | Other
        the other box says part of it | アアアア         | Whole, Other""",
    )
    fun `a text read alone as nothing goes only where another box says all of it`(
        case: String,
        other: String,
        lettering: String,
    ) = runTest {
        val engine = Numbered(
            """{"boxes": [{"n": 1, "kind": "speech", "text": "アアアアイイイイ", "translation": "Whole"}, """ +
                """{"n": 2, "kind": "speech", "text": "", "translation": ""}]}""",
            alone(other, "Other"),
        )
        val boxes = listOf(Box(100, 100, 300, 300), Box(100, 800, 300, 1000))

        val read =
            read(engine, PageMode.RAW, blocks = boxes.map { TextBlock(it, listOf(it.copy(bottom = it.top + 20))) })

        read.joinToString { it.lettering } shouldBe lettering
    }

    // Slice 20 of a murim chapter: the model gave the small bubble's block both bubbles' text and listed the large
    // bubble's block with it, far past a join's reach, and left that block out (or, as on a ZH page, answered it none)
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        left out | '' | none | 그건 | '' | alone
        answered none in its bubble | , {"n": 2, "kind": "none"} | own | 그건 | '' | alone
        its own part long | , {"n": 2, "kind": "none"} | own | 그건 정말로 아무래도 상관없는 일이지만 | '' | alone
        answered none in the same bubble | , {"n": 2, "kind": "none"} | shared | 그건 | '' | kept
        answered none on the art | , {"n": 2, "kind": "none"} | none | 그건 | '' | kept
        its far part too short to hold | , {"n": 2, "kind": "none"} | own | 그건 정말 | 그래 | beside""",
    )
    fun `a listed block past the join's reach, left out or in a bubble, is read alone, and so is the one listing it`(
        case: String,
        second: String,
        bubble: String,
        own: String,
        farPart: String,
        outcome: String,
    ) = runTest {
        val small = Box(300, 300, 360, 340)
        val large = Box(320, 500, 560, 640)
        val far = farPart.ifEmpty { "이건 싸움에 거추장스러우니 절벽 아래에 버려야겠군." }
        val asked = mutableListOf<String>()
        val engine = object : ReadsImages {
            override val boxes = BoxStyle.XY_1000
            private val alone = ArrayDeque(
                listOf(
                    """{"text": "$far", "translation": "Leave it below"}""",
                    """{"text": "$own", "translation": "That"}""",
                ),
            )

            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String =
                if (prompt.startsWith("This manga page has numbered")) {
                    """{"boxes": [{"n": 1, "with": [2], "kind": "speech", "text": "$own $far", """ +
                        """"translation": "That, and leave it below"}$second]}"""
                } else if (prompt.startsWith("This crop")) {
                    // The close-up asked for the whole of an over-long region's text finds no more of it
                    "{}"
                } else {
                    asked += prompt.take(40)
                    alone.removeFirstOrNull() ?: """{"text": "", "translation": ""}"""
                }
        }
        val shared = Box(290, 290, 570, 650)
        val blocks = listOf(
            TextBlock(small, listOf(Box(310, 305, 350, 335)), if (bubble == "shared") shared else small),
            TextBlock(
                large,
                (0 until 4).map { Box(340, 510 + it * 32, 540, 538 + it * 32) },
                mapOf("own" to large, "shared" to shared)[bubble],
            ),
        )

        val read = read(engine, PageMode.RAW, from = "ko", blocks = blocks)

        val expected = mapOf(
            "alone" to (listOf(own, far) to 2),
            "kept" to (listOf("$own $far") to 0),
            "beside" to (listOf("$own $far", far) to 1),
        ).getValue(outcome)
        read.map { it.original } shouldBe expected.first
        asked.size shouldBe expected.second
    }

    @ParameterizedTest(name = "instructions \"{0}\"")
    @CsvSource("'', false", "Use British spelling, true")
    fun `the page's question carries the user's own instructions, and nothing for none`(
        instructions: String,
        told: Boolean,
    ) = runTest {
        val asked = mutableListOf<String>()
        val engine = object : ReadsImages {
            override val boxes = BoxStyle.XY_1000

            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String {
                asked += prompt
                return """{"boxes": []}"""
            }
        }

        val _ = read(engine, PageMode.RAW, from = "ko", blocks = BLOCKS.take(1), instructions = instructions)

        asked.first().contains("own instructions for the translations") shouldBe told
        // Before the answer is set out, as a novel's prompt comes before its contract
        if (told) asked.first().substringBefore("Reply with only JSON") shouldContain instructions
    }

    // A small bubble read as 그건, and another the model answered as no text, which no answer lists
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        in a bubble of its own       | own    | ko | 그건;이건 싸움에 거추장스러우니 | 1
        on the art                   | none   | ko | 그건                            | 0
        in the read bubble           | shared | ko | 그건                            | 0
        on a page in Latin letters   | own    | en | 그건                            | 0""",
    )
    fun `a detected bubble no answer read is read alone`(
        case: String,
        bubble: String,
        from: String,
        originals: String,
        asks: Int,
    ) = runTest {
        val small = Box(300, 300, 360, 340)
        val large = Box(320, 500, 560, 640)
        var asked = 0
        val engine = object : ReadsImages {
            override val boxes = BoxStyle.XY_1000

            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String = when {
                prompt.startsWith("This manga page has numbered") ->
                    """{"boxes": [{"n": 1, "kind": "speech", "text": "그건", "translation": "That"},""" +
                        """ {"n": 2, "kind": "none", "text": ""}]}"""
                prompt.startsWith("This crop") -> "{}"
                else -> {
                    asked++
                    """{"text": "이건 싸움에 거추장스러우니", "translation": "A nuisance in a fight"}"""
                }
            }
        }
        val shared = Box(290, 290, 570, 650)
        val blocks = listOf(
            TextBlock(small, listOf(Box(310, 305, 350, 335)), if (bubble == "shared") shared else small),
            TextBlock(large, listOf(Box(340, 510, 540, 630)), mapOf("own" to large, "shared" to shared)[bubble]),
        )

        val read = read(engine, PageMode.RAW, from = from, blocks = blocks)

        read.map { it.original } shouldBe originals.split(";")
        asked shouldBe asks
    }

    // A balloon's two columns in a detected bubble (unless said), answered アレアレオヒメサマガデマシタヨ, and a block of
    // two 30 px lines elsewhere (on the art unless said), answered as the text given and read alone as given
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        a misread copy on the art, nothing alone   | アレアレカメヤマカデミンタ | true  | false | ''   | Ah                | 1
        a misread copy on the art, its own alone   | アレアレカメヤマカデミンタ | true  | false | ハナ | Ah, Flower        | 1
        a run too short to be a copy               | アレアカメヤマカデミンタ   | true  | false | ''   | Ah, Kameyama      | 0
        a copy in a bubble of its own              | アレアレカメヤマカデミンタ | true  | true  | ''   | Ah, Kameyama      | 0
        a run of a text on the art, not a bubble's | アレアレカメヤマカデミンタ | false | false | ''   | Ah, Kameyama      | 0""",
    )
    fun `a block on the art sharing a run of a bubble's text is read alone and keeps what it reads there`(
        case: String,
        text: String,
        balloonInBubble: Boolean,
        inBubble: Boolean,
        alone: String,
        lettering: String,
        asked: Int,
    ) = runTest {
        val balloon = TextBlock(
            Box(100, 100, 160, 400),
            listOf(Box(100, 100, 130, 400), Box(130, 100, 160, 400)),
            bubble = Box(80, 80, 180, 420).takeIf { balloonInBubble },
        )
        val leg = Box(400, 600, 460, 1000)
        val block = TextBlock(leg, listOf(Box(400, 600, 430, 1000), Box(430, 600, 460, 1000)), leg.takeIf { inBubble })
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "アレアレオヒメサマガデマシタヨ", "translation": "Ah"}, """ +
                """{"n": 2, "text": "$text", "translation": "Kameyama"}]}""",
            """{"text": "$alone", "translation": "Flower"}""",
        )

        val read = read(engine, PageMode.RAW, blocks = listOf(balloon, block))

        read.joinToString { it.lettering } shouldBe lettering
        engine.readAgain shouldBe asked
    }

    @Test
    fun `a copy on the art left untranslated, read alone, is not asked the same again`() = runTest {
        val balloon = TextBlock(
            Box(100, 100, 160, 400),
            listOf(Box(100, 100, 130, 400), Box(130, 100, 160, 400)),
            bubble = Box(80, 80, 180, 420),
        )
        val leg = Box(400, 600, 460, 1000)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "アレアレオヒメサマガデマシタヨ", "translation": "Ah"}, """ +
                """{"n": 2, "text": "アレアレカメヤマカデミンタ", "translation": ""}]}""",
            """{"text": "アレアレカメヤマカデミンタ", "translation": ""}""",
        )

        val lines = listOf(Box(400, 600, 430, 1000), Box(430, 600, 460, 1000))

        read(engine, PageMode.RAW, blocks = listOf(balloon, TextBlock(leg, lines)))

        engine.readAgain shouldBe 1
    }

    // Text outside the blocks read alone (kept as its own), and a mark over the art read alone as a mark
    enum class ReadAlone(val page: String, val from: String) {
        OUTSIDE(
            """{"boxes": [{"n": 1, "text": "ア", "translation": "Hola"}], """ +
                """"outside": [{"box": [500, 600, 700, 700], "text": "ダメ", "translation": ""}]}""",
            "ja",
        ),
        MARK(
            """{"boxes": [{"n": 1, "text": "안녕하세요", "translation": "Hello"}, """ +
                """{"n": 2, "kind": "sound", "text": "재잘", "translation": ""}]}""",
            "ko",
        ),
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ReadAlone::class)
    fun `no question a page read asks keeps a garbled reply for a later run`(case: ReadAlone) = runTest {
        val speech = TextBlock(Box(100, 100, 160, 400), listOf(Box(100, 100, 160, 400)), bubble = Box(80, 80, 180, 420))
        val mark = Box(400, 600, 430, 660)
        val engine = Ruled(Numbered(case.page, """{"text": "재잘", "translation": ""}"""))

        read(engine, PageMode.RAW, from = case.from, blocks = listOf(speech, TextBlock(mark, listOf(mark))))

        engine.keepsGarbled.shouldNotBeEmpty()
        engine.keepsGarbled shouldNotContain true
    }

    // A detected block's sound effect translated without being written out keeps its English once read alone; with no
    // kind it is a mark's junk, and a box the model gave outside every block is not detected text
    @ParameterizedTest(name = "{0} {1}: kept {2}")
    @CsvSource("block, sfx, true", "block, none, false", "block, speech, false", "outside, sfx, false")
    fun `a sound effect translated without its text written out keeps its English`(
        where: String,
        kind: String,
        kept: Boolean,
    ) = runTest {
        val speech =
            TextBlock(Box(100, 100, 160, 400), listOf(Box(100, 100, 160, 400)), bubble = Box(80, 80, 180, 420))
        val effect = Box(400, 600, 460, 700)
        val sound = """{"kind": "$kind", "text": "", "translation": "Splash!"}"""
        val engine = Numbered(
            if (where == "block") {
                """{"boxes": [{"n": 1, "text": "起きて", "translation": "Wake up"}, """ +
                    """{"n": 2, ${sound.drop(1)}]}"""
            } else {
                """{"boxes": [{"n": 1, "text": "起きて", "translation": "Wake up"}], "outside": [""" +
                    """{"box": [700, 100, 800, 150], ${sound.drop(1)}]}"""
            },
            """{"text": "", "translation": ""}""",
        )

        val read =
            read(engine, PageMode.RAW, from = "ja", blocks = listOf(speech, TextBlock(effect, listOf(effect))))

        ("Splash!" in read.map { it.lettering }) shouldBe kept
    }

    // Read alone once, as a blank block is, so it meets the checks any read text does
    @Test
    fun `a sound effect given English with no text is read alone and takes what that read writes out`() = runTest {
        val speech = TextBlock(Box(100, 100, 160, 400), listOf(Box(100, 100, 160, 400)), bubble = Box(80, 80, 180, 420))
        val effect = Box(400, 600, 460, 700)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "起きて", "translation": "Wake up"}, """ +
                """{"n": 2, "kind": "sfx", "text": "", "translation": "Splash!"}]}""",
            """{"text": "ゴシゴシ", "translation": "Scrub scrub"}""",
        )

        val read = read(engine, PageMode.RAW, from = "ja", blocks = listOf(speech, TextBlock(effect, listOf(effect))))

        read.map { it.original to it.lettering } shouldBe listOf("起きて" to "Wake up", "ゴシゴシ" to "Scrub scrub")
    }

    @Test
    fun `two joined blocks of a sound effect given English alone keep both parts of it`() = runTest {
        val speech = TextBlock(Box(100, 100, 160, 400), listOf(Box(100, 100, 160, 400)), bubble = Box(80, 80, 180, 420))
        val first = Box(400, 600, 460, 700)
        val second = Box(470, 600, 530, 700)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "起きて", "translation": "Wake up"}, """ +
                """{"n": 2, "with": [3], "kind": "sfx", "text": "", "translation": "Scrub"}, """ +
                """{"n": 3, "with": [2], "kind": "sfx", "text": "", "translation": "scrub"}]}""",
            """{"text": "", "translation": ""}""",
        )

        val read = read(
            engine,
            PageMode.RAW,
            from = "ja",
            blocks = listOf(speech, TextBlock(first, listOf(first)), TextBlock(second, listOf(second))),
        )

        read.map { it.lettering } shouldBe listOf("Wake up", "Scrub scrub")
    }

    // The mark read asks whether it is a mark at all; read as the same untranslated text, the sound effect is then
    // asked the read alone's own question once, and takes that answer
    @Test
    fun `a sound effect a mark read left untranslated is read alone once more for its own answer`() = runTest {
        val speech = TextBlock(Box(100, 100, 160, 400), listOf(Box(100, 100, 160, 400)), bubble = Box(80, 80, 180, 420))
        val mark = Box(400, 600, 430, 660)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "안녕하세요", "translation": "Hello"}, """ +
                """{"n": 2, "kind": "sound", "text": "재잘", "translation": ""}]}""",
            """{"text": "재잘", "translation": ""}""",
            """{"text": "재잘", "translation": "Chirp"}""",
        )

        val read = read(engine, PageMode.RAW, from = "ko", blocks = listOf(speech, TextBlock(mark, listOf(mark))))

        (read.map { it.lettering } to engine.readAgain) shouldBe (listOf("Hello", "Chirp") to 2)
    }

    // A speech balloon in a detected bubble, and a block of one 30 px line elsewhere (on the art unless said) answered as
    // the text given on a page of a series in the language given, read alone as given
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        a squiggle, kana alone on a Korean page      | ko | 느~      | false | ジ    | Hello         | 1
        a squiggle, nothing alone                    | ko | 느~      | false | ''    | Hello         | 1
        strokes, punctuation alone                   | ja | ハーッ   | false | ！！  | Hello         | 1
        a sound effect read alone as itself          | ko | 재잘     | false | 재잘  | Hello, Chirp  | 1
        a Korean page, the series read as Japanese   | ja | 재잘     | false | 재잘  | Hello, Chirp  | 1
        a sound effect read alone in part            | ko | 재잘     | false | 재채  | Hello, Chirp  | 1
        read alone in the other kana                 | ja | ハーッ   | false | はっ  | Hello, Chirp  | 1
        a misread the read alone corrects            | zh | 嗶！     | false | 嗡嗡  | Hello, Alone  | 1
        a long vowel mark alone, the page writes one | ja | ハーッ   | false | ーー  | Hello         | 1
        long vowel marks on the art read as marks    | ja | ーー!    | false | ーー  | Hello, Chirp  | 1
        middle dots on the art read as marks         | ja | ・・・   | false | ・・・ | Hello, Chirp  | 1
        long vowel marks on the art, nothing alone   | ja | ーー!    | false | ''    | Hello         | 1
        kana alone on a Chinese page                 | zh | 嗶！     | false | がっ  | Hello         | 1
        read alone garbled                           | ko | 재잘     | false | {     | Hello, Chirp  | 1
        a short line in a bubble                     | ko | 느~      | true  | ''    | Hello, Chirp  | 0
        a longer text on the art                     | ko | 허구한날 | false | ''    | Hello, Chirp  | 0""",
    )
    fun `a short block on the art read alone goes as a mark, or takes that read where it differs throughout`(
        case: String,
        from: String,
        text: String,
        inBubble: Boolean,
        alone: String,
        lettering: String,
        asked: Int,
    ) = runTest {
        val speech = TextBlock(Box(100, 100, 160, 400), listOf(Box(100, 100, 160, 400)), bubble = Box(80, 80, 180, 420))
        val mark = Box(400, 600, 430, 660)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "안녕하세요", "translation": "Hello"}, """ +
                """{"n": 2, "kind": "sound", "text": "$text", "translation": "Chirp"}]}""",
            if (alone == "{") "{" else """{"text": "$alone", "translation": "Alone"}""",
        )
        val blocks = listOf(speech, TextBlock(mark, listOf(mark), mark.takeIf { inBubble }))

        val read = read(engine, PageMode.RAW, from = from, blocks = blocks)

        read.joinToString { it.lettering } shouldBe lettering
        engine.readAgain shouldBe asked
    }

    // A block in a bubble of its own (over the art where not), read as given: its punctuation answers a bubble of sound
    // marks, so an engine that charges is asked nothing more, where a stroke of the art read as one is asked about
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        marks handed back in a bubble | 「……っ！」 | 「……っ！」 | true  | 0 | true
        marks left out in a bubble    | 「……っ！」 | ''          | true  | 0 | true
        a word left out in a bubble   | えっ！       | ''          | true  | 1 | true
        marks handed back on the art  | っ！         | っ！        | false | 1 | false
        a run of marks on the art     | っっっっ！   | っっっっ！  | false | 1 | true""",
    )
    fun `a bubble of sound marks is not asked about again`(
        case: String,
        text: String,
        translation: String,
        inBubble: Boolean,
        asked: Int,
        stays: Boolean,
    ) = runTest {
        val mark = Box(400, 600, 430, 660)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "はい、そうです", "translation": "Hello"}, """ +
                """{"n": 2, "kind": "sfx", "text": "$text", "translation": "$translation"}]}""",
            if (inBubble) """{"text": "$text", "translation": "Eh!"}""" else """{"text": "", "translation": ""}""",
        )
        val speech = TextBlock(Box(100, 100, 160, 400), listOf(Box(100, 100, 160, 400)), bubble = Box(80, 80, 180, 420))

        val read = read(
            engine,
            PageMode.RAW,
            blocks = listOf(speech, TextBlock(mark, listOf(mark), mark.takeIf { inBubble })),
        )

        (engine.readAgain to (text in read.map { it.original })) shouldBe (asked to stays)
    }

    // Over the art its box is asked about under the very question a bubble's was before its marks answered it
    @ParameterizedTest(name = "kept {0}: lettered {1}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        っっっっ！ and Ngh! | Hello, Ngh!
        nothing             | Hello, ''""",
    )
    fun `a bubble of sound marks takes an answer in words kept for it, asking nothing`(
        kept: String,
        lettering: String,
    ) = runTest {
        val mark = Box(400, 600, 430, 660)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "はい、そうです", "translation": "Hello"}, """ +
                """{"n": 2, "kind": "sfx", "text": "っっっっ！", "translation": ""}]}""",
            if (kept == "nothing") {
                "garbled"
            } else {
                kept.split(" and ").let { (text, words) -> """{"text": "$text", "translation": "$words"}""" }
            },
        )
        val speech = TextBlock(Box(100, 100, 160, 400), listOf(Box(100, 100, 160, 400)), bubble = Box(80, 80, 180, 420))
        val storage = TranslationStorage(MemoryTranslationCache(), mockk(relaxed = true), NoPendingCarries)
        suspend fun read(inBubble: Boolean): List<PageRegion> {
            val answers = ImageAnswers(
                storage.session(),
                IMAGE_CHAPTER,
                "es",
                Long.MAX_VALUE,
                "reader",
                null,
                PaidRequests(),
                { true },
            ) { false }
            val block = TextBlock(mark, listOf(mark), mark.takeIf { inBubble })
            val gated = GatedImages(engine, SpendGate({ true }) { true }, answers)
            return read(gated, PageMode.RAW, blocks = listOf(speech, block))
        }
        val _ = read(inBubble = false)
        engine.readAgain shouldBe 1

        val read = read(inBubble = true)

        read.joinToString { it.lettering } shouldBe lettering.replace("''", "")
        engine.readAgain shouldBe 1
    }

    // The same box kept as no text, as where an earlier page read answered it blank, says nothing of these marks, nor
    // does a reply of marks alone or one read in a script the page has none of
    @ParameterizedTest(name = "page {0}, kept {1} as {2}: {3}")
    @CsvSource(
        "……っ！, '', '', ……っ！",
        "……っ！, ……っ！, ...!, ……っ！",
        "……っ！, 응, Yes, ……っ！",
        "……っ！, えっ！, Eh!, Eh!",
        "Eep!, ……っ！, Ngh!, Eep!",
    )
    fun `a bubble of sound marks takes only words kept for its box, where its page's read gave none`(
        answered: String,
        heard: String,
        kept: String,
        lettering: String,
    ) = runTest {
        val mark = Box(400, 600, 430, 660)
        val page = Engine(BoxStyle.XY_1000, """{"boxes": [{"n": 1, "text": "……っ！", "translation": "$answered"}]}""")
        val engine = object : ImageQuestions by page.questions() {
            override suspend fun <T : Any> keptAboutImage(jpeg: ByteArray, prompt: String, read: (String) -> T?): T? =
                read("""{"text": "$heard", "translation": "$kept"}""")
        }

        val read = read(engine, PageMode.RAW, blocks = listOf(TextBlock(mark, listOf(mark), mark)))

        read.map { it.original to it.lettering } shouldBe listOf("……っ！" to lettering)
    }

    // A short block on the art read alone as a kanji, on a page whose read wrote none: Japanese and Korean write Han
    // too, so it is no mark of a foreign script
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        a Japanese page read in kana | ja | ドキドキ   | ゴ
        a Korean page read in Hangul | ko | 안녕하세요 | 쾅""",
    )
    fun `a short block on the art read alone in kanji stays on a page whose read wrote none`(
        case: String,
        from: String,
        speech: String,
        text: String,
    ) = runTest {
        val bubble = TextBlock(Box(100, 100, 160, 400), listOf(Box(100, 100, 160, 400)), bubble = Box(80, 80, 180, 420))
        val mark = Box(400, 600, 430, 660)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "$speech", "translation": "Hello"}, """ +
                """{"n": 2, "kind": "sound", "text": "$text", "translation": "Rumble"}]}""",
            """{"text": "轟", "translation": "Alone"}""",
        )

        val read = read(engine, PageMode.RAW, from = from, blocks = listOf(bubble, TextBlock(mark, listOf(mark))))

        read.joinToString { it.lettering } shouldBe "Hello, Alone"
    }

    // The other side of that: a stroke read alone as 一 and answered with nothing passes only by Han being shared, so
    // on a page whose read wrote no Han it is a mark, as kana alone would be on a Korean page
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        a Japanese page read in kana | ja | ドキドキ   | ゴ
        a Korean page read in Hangul | ko | 안녕하세요 | 쾅""",
    )
    fun `a stroke read alone as a kanji that answers nothing goes from a page whose read wrote none`(
        case: String,
        from: String,
        speech: String,
        text: String,
    ) = runTest {
        val bubble = TextBlock(Box(100, 100, 160, 400), listOf(Box(100, 100, 160, 400)), bubble = Box(80, 80, 180, 420))
        val mark = Box(400, 600, 430, 660)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "$speech", "translation": "Hello"}, """ +
                """{"n": 2, "kind": "sound", "text": "$text", "translation": "Rumble"}]}""",
            """{"text": "一", "translation": ""}""",
        )

        val read = read(engine, PageMode.RAW, from = from, blocks = listOf(bubble, TextBlock(mark, listOf(mark))))

        read.joinToString { it.lettering } shouldBe "Hello"
    }

    // A bubble of long vowel marks is lettering in the original, though no script's: its English is lettered
    @Test
    fun `a bubble of long vowel marks keeps its English`() = runTest {
        val bubble = TextBlock(Box(100, 100, 160, 400), listOf(Box(100, 100, 160, 400)), bubble = Box(80, 80, 180, 420))
        val engine = Numbered("""{"boxes": [{"n": 1, "text": "ーー!", "translation": "Ahhh!"}]}""")

        val read = read(engine, PageMode.RAW, from = "ja", blocks = listOf(bubble))

        read.joinToString { it.lettering } shouldBe "Ahhh!"
    }

    // As a short line in a detected bubble: a balloon the detector missed is speech too, never put to the mark question
    @Test
    fun `a short line in a balloon the detector missed is not read alone as a mark`() = runTest {
        val speech = TextBlock(Box(100, 100, 160, 400), listOf(Box(100, 100, 160, 400)), bubble = Box(80, 80, 180, 420))
        val short = Box(400, 600, 430, 660)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "안녕하세요", "translation": "Hello"}, """ +
                """{"n": 2, "kind": "sound", "text": "느~", "translation": "Chirp"}]}""",
            """{"text": "", "translation": ""}""",
        )
        val blocks =
            listOf(speech, TextBlock(short, listOf(short), paper = Paper(Box(390, 590, 440, 670), isBalloon = true)))

        val read = read(engine, PageMode.RAW, from = "ko", blocks = blocks)

        (read.joinToString { it.lettering } to engine.readAgain) shouldBe ("Hello, Chirp" to 0)
    }

    // A block of one glyph, 20 px, read as eight characters: its box holds far less than they need, so the crop round it
    // (out 160 px each way, from 0 to 280 across and down) is asked for a box round all of the text, and a box running
    // to the crop's right or bottom edge (280, short of the page's) is asked again from a crop three times as wide (out
    // 480 px, 0 to 600 across and down). The other block is answered as given, as no text where its kind is none
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        a glyph of a long line | 攜手同心共渡難關 | {"box": [100, 0, 900, 500]} | | イ | speech | 28, 0, 252, 140 | 1 | true
        a glyph of a long line, no answer | 攜手同心共渡難關 | { | | イ | speech | 100, 100, 120, 120 | 1 | false
        a box leaving out the part found | 攜手同心共渡難關 | {"box": [0, 600, 400, 900]} | | イ | speech | 100, 100, 120, 120 | 1 | false
        a box over another block's text | 攜手同心共渡難關 | {"box": [100, 0, 900, 900]} | | イ | speech | 100, 100, 120, 120 | 1 | false
        a box over a block read as no text | 攜手同心共渡難關 | {"box": [100, 0, 900, 900]} | | '' | none | 28, 0, 252, 252 | 1 | true
        a box over a block answered blank, read alone | 攜手同心共渡難關 | {"box": [100, 0, 900, 900]} | | '' | speech | 100, 100, 120, 120 | 2 | false
        a box cut at the crop's edge | 攜手同心共渡難關 | {"box": [100, 0, 1000, 500]} | {"box": [0, 0, 500, 200]} | イ | speech | 0, 0, 300, 120 | 2 | true
        cut, and no answer wider | 攜手同心共渡難關 | {"box": [100, 0, 1000, 500]} | { | イ | speech | 28, 0, 280, 140 | 2 | true
        cut, the wider box over another's text | 攜手同心共渡難關 | {"box": [100, 0, 1000, 500]} | {"box": [0, 0, 500, 500]} | イ | speech | 28, 0, 280, 140 | 2 | true
        a block holding its text | 攜手 | {"text": "攜手"} | | イ | speech | 100, 100, 120, 120 | 1 | false""",
    )
    fun `a region whose block holds a glyph of its text is boxed round all of it`(
        case: String,
        text: String,
        answer: String,
        wider: String?,
        otherText: String?,
        otherKind: String,
        box: String,
        asked: Int,
        whole: Boolean,
    ) = runTest {
        // Another block, answered apart, beside the glyph at 200..240 x 200..240
        val glyph = Box(100, 100, 120, 120)
        val other = Box(200, 200, 240, 240)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "$text", "translation": "Together"}, """ +
                """{"n": 2, "kind": "$otherKind", "text": "${otherText.orEmpty()}", "translation": "Hi"}]}""",
            *listOfNotNull(answer, wider).toTypedArray(),
        )

        val read =
            read(
                engine,
                PageMode.RAW,
                // Off a bubble where it is answered as no text, which a bubble no answer read would be read alone for
                blocks = listOf(
                    TextBlock(glyph, listOf(glyph)),
                    TextBlock(other, listOf(other), bubble = other.takeIf { otherKind != "none" }),
                ),
            )

        read.first().whole shouldBe whole
        val b = read.first().box
        val (l, t, r, bottom) = box.split(",").map { it.trim().toFloat() }
        listOf(b.left * 720, b.top * 1500, b.right * 720, b.bottom * 1500).zip(listOf(l, t, r, bottom))
            .all { (got, want) -> abs(got - want) < 1 } shouldBe true
        engine.readAgain shouldBe asked
    }

    // Long vowel marks are glyphs of a line's length: a block one glyph big in a bubble, read as ドーーン, holds far less
    // than its four glyphs need, so the crop round it (out 80 px each way) is asked for a box round all of its text
    @Test
    fun `a block read with long vowel marks is boxed round all of its text by every glyph it holds`() = runTest {
        val glyph = Box(100, 100, 120, 120)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "ドーーン", "translation": "Boom"}]}""",
            """{"box": [100, 100, 900, 900]}""",
        )
        val bubble = TextBlock(glyph, listOf(glyph), bubble = Box(90, 90, 130, 130))

        val read = read(engine, PageMode.RAW, blocks = listOf(bubble))

        read.single().whole shouldBe true
    }

    // A title at 100..500 x 100..150, and a stroke of it the detector boxed apart, answered blank and read alone
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        a few characters inside the title     | 300, 105, 330, 145 | 渡               | false
        the title again inside it             | 300, 105, 330, 145 | 攜手同心共渡難關 | false
        other text inside it                  | 300, 105, 330, 145 | 國軍投入花蓮地震 | true
        a few characters mostly outside it    | 480, 105, 560, 145 | 渡               | true
        the title again, apart from it        | 100, 300, 130, 340 | 攜手同心共渡難關 | true
        the title again, across its edge      | 480, 105, 560, 145 | 攜手同心共渡難關 | false
        the title misread inside it           | 300, 105, 330, 145 | 攜手同心共渡難問 | false
        a line one character apart, across it | 480, 105, 560, 145 | 攜手同心共渡難問 | true""",
    )
    fun `a block read alone as a stroke of another region's lettering is no region`(
        case: String,
        stroke: String,
        alone: String,
        kept: Boolean,
    ) = runTest {
        val title = Box(100, 100, 500, 150)
        val (l, t, r, b) = stroke.split(",").map { it.trim().toInt() }
        val engine = Numbered(
            """{"boxes": [{"n": 1, "kind": "caption", "text": "攜手同心共渡難關", "translation": "Together"}, """ +
                """{"n": 2, "kind": "caption", "text": "", "translation": ""}]}""",
            """{"text": "$alone", "translation": "Alone"}""",
            // Where the stroke reads as the title again, the title is read alone too, and reads as itself
            """{"text": "攜手同心共渡難關", "translation": "Together"}""",
        )

        val read = read(
            engine,
            PageMode.RAW,
            blocks = listOf(TextBlock(title, listOf(title)), TextBlock(Box(l, t, r, b), listOf(Box(l, t, r, b)))),
        )

        read.map { it.lettering } shouldBe listOfNotNull("Together", "Alone".takeIf { kept })
    }

    // A block answered blank and read alone, apart from a title the page read as given
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        kana on a page read in Han           | 攜手同心共渡難關 | カ     | false
        Hangul on a page read in Han         | 攜手同心共渡難關 | 쾅     | false
        Han on a page read in Han            | 攜手同心共渡難關 | 點     | true
        a sound effect in kana on a Han page | 攜手同心共渡難關 | ドーン | true
        Han on a page read in kana           | ドキドキする     | 何     | true
        hiragana on a page read in katakana  | ドキドキ         | か     | true
        a long vowel mark, the page has one  | ドキドキー       | ー     | false""",
    )
    fun `one kana or Hangul character read alone in a script the page's read wrote none of is a mark, no region`(
        case: String,
        title: String,
        alone: String,
        kept: Boolean,
    ) = runTest {
        val titleBox = Box(100, 100, 500, 150)
        val block = Box(100, 300, 130, 340)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "kind": "caption", "text": "$title", "translation": "Together"}, """ +
                """{"n": 2, "kind": "caption", "text": "", "translation": ""}]}""",
            """{"text": "$alone", "translation": "Alone"}""",
        )

        val read = read(
            engine,
            PageMode.RAW,
            blocks = listOf(TextBlock(titleBox, listOf(titleBox)), TextBlock(block, listOf(block))),
        )

        read.map { it.lettering } shouldBe listOfNotNull("Together", "Alone".takeIf { kept })
    }

    // Only a block read alone is taken for a stroke: one the page read answered stays, inside the title or not (read
    // alone as itself, as a short block on the art is)
    @Test
    fun `a block the page read answered is no stroke, whatever box holds it`() = runTest {
        val title = Box(100, 100, 500, 150)
        val sign = Box(300, 105, 330, 145)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "kind": "caption", "text": "攜手同心共渡難關", "translation": "Together"}, """ +
                """{"n": 2, "kind": "caption", "text": "渡", "translation": "Ferry"}]}""",
            """{"text": "渡", "translation": "Cross"}""",
        )

        val read =
            read(engine, PageMode.RAW, blocks = listOf(TextBlock(title, listOf(title)), TextBlock(sign, listOf(sign))))

        read.map { it.lettering } shouldBe listOf("Together", "Ferry")
    }

    // Two strokes boxed apart, overlapping, each read alone as the same text: the first stays
    @Test
    fun `of two blocks read alone as the same text across each other, the first stays`() = runTest {
        val a = Box(100, 100, 160, 140)
        val b = Box(150, 100, 210, 140)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "", "translation": ""}, {"n": 2, "text": "", "translation": ""}]}""",
            """{"text": "國軍投入花蓮地震", "translation": "First"}""",
            """{"text": "國軍投入花蓮地震", "translation": "Second"}""",
        )

        val read = read(engine, PageMode.RAW, blocks = listOf(TextBlock(a, listOf(a)), TextBlock(b, listOf(b))))

        read.map { it.lettering } shouldBe listOf("First")
    }

    // A, D and E (beside A) joined, refused as the box round them takes in B; the model gave A the whole sentence
    @Test
    fun `a refused join's blocks are each read alone, its partner answered as no text too`() = runTest {
        val e = Box(210, 100, 300, 300)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "with": [4, 5], "text": "アエ", "translation": "Hola bye"}, """ +
                """{"n": 2, "text": "イ", "translation": "Hey"}, """ +
                """{"n": 4, "with": [1], "text": "", "translation": ""}, """ +
                """{"n": 5, "kind": "none", "text": "", "translation": ""}]}""",
            """{"text": "ア", "translation": "Hola"}""",
            """{"text": "エ", "translation": "Bye"}""",
        )

        val read = read(engine, PageMode.RAW, blocks = BLOCKS + TextBlock(e, listOf(e)))

        (read.joinToString { "${it.lettering}@${named(it.box)}" } to engine.readAgain) shouldBe
            ("Hola@A, Hey@B, Bye@D" to 3)
    }

    // A and B joined by the model; each read again alone answers its own part. Found: the bubble detector's, balloons
    // the detector missed, a balloon and loose paper (a white panel) beside it, two loose papers (sky a line cuts), or
    // two loose papers with two walls between (loose balloons)
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        in one detected bubble                   | ja | 100 | detected | Hola hey@AB
        in two detected bubbles                  | ja | 300 | detected | Hola@A, Hey@B
        in two balloons the detector missed      | ja | 300 | balloon  | Hola@A, Hey@B
        in one balloon the detector missed       | ja | 100 | balloon  | Hola hey@AB
        in a balloon and on paper beside it      | ja | 300 | mixed    | Hola@A, Hey@B
        on two loose papers                      | ja | 300 | loose    | Hola hey@AB
        on two loose papers walled apart         | ja | 300 | walled   | Hola@A, Hey@B
        in no detected bubble                    | ja |  -1 | detected | Hola hey@AB
        in two bubbles, a page in Latin letters  | fr | 300 | detected | Hola hey@AB""",
    )
    fun `a join from a bubble to text on other paper is refused, so each is read and lettered as its own`(
        case: String,
        from: String,
        secondBubbleTop: Int,
        found: String,
        regions: String,
    ) = runTest {
        val first = Box(50, 50, 250, 310).takeIf { secondBubbleTop >= 0 }
        val second = first?.let { if (secondBubbleTop == 100) it else Box(50, 300, 250, 600) }
        val blocks = if (found == "detected") {
            listOf(TextBlock(A, listOf(A), first), TextBlock(B, listOf(B), second))
        } else {
            listOf(
                TextBlock(
                    A,
                    listOf(A),
                    paper = first?.let { Paper(it, isBalloon = found == "balloon" || found == "mixed") },
                    apartFrom = if (found == "walled") setOf(B) else emptySet(),
                ),
                TextBlock(B, listOf(B), paper = second?.let { Paper(it, isBalloon = found == "balloon") }),
            )
        }
        val engine = Numbered(
            """{"boxes": [{"n": 1, "with": [2], "text": "アイ", "translation": "Hola hey"}, """ +
                """{"n": 2, "with": [1], "text": "", "translation": ""}]}""",
            """{"text": "ア", "translation": "Hola"}""",
            """{"text": "イ", "translation": "Hey"}""",
        )

        val read = read(engine, PageMode.RAW, from = from, blocks = blocks)

        read.joinToString { "${it.lettering}@${named(it.box)}" } shouldBe regions
    }

    // A block read again alone is a request paid for on a charging engine
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        a block answered as no text          | ja | none
        a blank block on a Latin-script page | fr | speech""",
    )
    fun `a block that cannot read into text costs no further request`(case: String, from: String, kind: String) =
        runTest {
            val engine = Numbered(
                """{"boxes": [{"n": 1, "text": "ア", "translation": "Hola"}, """ +
                    """{"n": 3, "kind": "$kind", "text": "", "translation": ""}]}""",
            )

            read(engine, PageMode.RAW, from = from, blocks = BLOCKS)

            engine.readAgain shouldBe 0
        }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = ["answered blank | ''", "copied back | お前"])
    fun `a raw page's block the numbered read left untranslated is read once more alone`(
        case: String,
        translation: String,
    ) = runTest {
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "お前", "translation": "$translation"}]}""",
            """{"text": "お前", "translation": "You"}""",
        )

        read(engine, PageMode.RAW, blocks = BLOCKS.take(1)).single().lettering shouldBe "You"
    }

    @Test
    fun `Retry after a block answered blank asks only that block again and replays the page read`() = runTest {
        val rows = mutableMapOf<String, String>()
        val cache = object : TranslationCacheRepository {
            override suspend fun get(keys: Collection<String>) = rows.filterKeys { it in keys }
            override suspend fun put(entries: Map<String, String>, chapter: CachedChapter?) = rows.putAll(entries)
            override suspend fun forget(
                keys: Collection<String>,
                chapters: Collection<CachedChapter>,
            ) {
                val _ = rows.keys.removeAll(keys.toSet())
            }
            override suspend fun clear() = rows.clear()
        }
        val storage = TranslationStorage(cache, mockk(relaxed = true), NoPendingCarries)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "お前", "translation": ""}]}""",
            """{"text": "お前", "translation": ""}""",
            """{"text": "お前", "translation": "You"}""",
        )
        val asked = mutableListOf<String>()
        val counted = object : ReadsImages by engine {
            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String) =
                engine.askAboutImage(jpeg, prompt).also { asked += prompt.substringBefore(' ') }
        }
        suspend fun run() = read(
            GatedImages(
                counted,
                SpendGate({
                    true
                }) { true },
                ImageAnswers(storage.session(), IMAGE_CHAPTER, "en", Long.MAX_VALUE, "reader", null, PaidRequests(), {
                    true
                }) { true },
            ),
            PageMode.RAW,
            blocks = BLOCKS.take(1),
        )
        val _ = run()
        asked.clear()

        val again = run()

        (again.single().lettering to asked) shouldBe ("You" to listOf("Read"))
    }

    // The page read answers a caption's own block blank and gives a far block (texture under it) the caption; read alone,
    // the caption's block reads it, so the far block is read alone too and keeps what it reads there
    @ParameterizedTest(name = "far block alone: {0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        ''                   | Please        | 2
        快點                 | Please, Hurry | 2
        懇請大家持續給予支持 | Please, Please | 2""",
    )
    fun `a far block given a caption another block reads alone keeps what it reads alone`(
        alone: String,
        lettering: String,
        asked: Int,
    ) = runTest {
        fun reading(
            text: String,
        ) = """{"text": "$text", "translation": "${if (text.startsWith("快")) "Hurry" else "Please"}"}"""
        val caption = Box(100, 100, 300, 300)
        val far = Box(400, 600, 800, 640)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "kind": "speech", "text": "", "translation": ""}, """ +
                """{"n": 2, "kind": "speech", "text": "懇請大家持續給予支持", "translation": "Please"}]}""",
            reading("懇請大家持續給予支持"),
            reading(alone),
        )

        val read = read(
            engine,
            PageMode.RAW,
            from = "zh",
            blocks = listOf(TextBlock(caption, listOf(Box(100, 100, 300, 120))), TextBlock(far, listOf(far))),
        )

        (read.joinToString { it.lettering } to engine.readAgain) shouldBe (lettering to asked)
    }

    // A sign on the art set far smaller than the page's text is small print drawn into the scene: left as drawn, a note
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        small print on the art  | 24 | 8  | sign   | art    | ''                            | ROC, note | 1
        small print in a bubble | 24 | 8  | sign   | bubble | ''                            | ROC       | 0
        small print in a walled balloon | 24 | 8 | sign | walled | ''                        | ROC       | 0
        read as speech          | 24 | 8  | speech | art    | ''                            | ROC       | 0
        a sign its box holds    | 60 | 20 | sign   | art    | ''                            | ROC       | 0
        a title's stroke        | 8  | 8  | sign   | art    | {"box": [100, 100, 900, 900]} | ROC       | 1""",
    )
    fun `small print on the art is left as drawn`(
        case: String,
        long: Int,
        thick: Int,
        kind: String,
        place: String,
        whole: String,
        lettered: String,
        asked: Int,
    ) = runTest {
        // A speech block at the page's glyph, and a line of four characters on the art; one holding little of its text
        // is asked to be boxed whole first, and one left as drawn is asked to be read whole
        val speech = TextBlock(Box(100, 100, 140, 300), listOf(Box(100, 100, 120, 300), Box(120, 100, 140, 300)))
        val line = Box(400, 600, 400 + long, 600 + thick)
        val small = TextBlock(
            line,
            listOf(line),
            bubble = Box(380, 580, 480, 660).takeIf { place == "bubble" },
            paper = Paper(Box(60, 140, 140, 310), isBalloon = true).takeIf { place == "walled" },
        )
        val engine = Numbered(
            """{"boxes": [{"n": 1, "kind": "speech", "text": "君はこの數字", "translation": "Well"}, """ +
                """{"n": 2, "kind": "$kind", "text": "中華民國", "translation": "ROC"}]}""",
            *listOfNotNull(whole.takeIf { it.isNotEmpty() }).toTypedArray(),
        )

        val read = read(engine, PageMode.RAW, from = "zh", blocks = listOf(speech, small))

        val other = read.filter { it.lettering != "Well" }
            .joinToString { it.lettering + if (it.drawing) ", note" else "" }
        (other to engine.readAgain) shouldBe (lettered to asked)
    }

    // Small print on the art (as above) asked to be read whole: the box it gives holds the line, and the close re-read of
    // that box answers first; where that re-read gives nothing, the whole read's own answer is taken if it is one
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        re-read answers | {"original": "中華民國萬歲", "translation": "ROC forever"} | 中華民國萬歲 | ROC forever, note
        whole read's answer | { | Long live ROC | Long live ROC, note
        whole read untranslated | { | 中華民國萬歲 | ROC, note""",
    )
    fun `a drawing read whole takes the close re-read of its box, else the whole read's own answer`(
        case: String,
        reread: String,
        translation: String,
        lettered: String,
    ) = runTest {
        val speech = TextBlock(Box(100, 100, 140, 300), listOf(Box(100, 100, 120, 300), Box(120, 100, 140, 300)))
        val line = Box(400, 600, 424, 608)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "kind": "speech", "text": "君はこの數字", "translation": "Well"}, """ +
                """{"n": 2, "kind": "sign", "text": "中華民國", "translation": "ROC"}]}""",
            """{"box": [300, 400, 700, 600], "text": "中華民國萬歲", "translation": "$translation"}""",
            reread,
        )

        val read = read(engine, PageMode.RAW, from = "zh", blocks = listOf(speech, TextBlock(line, listOf(line))))

        read.filter { it.lettering != "Well" }.joinToString { it.lettering + if (it.drawing) ", note" else "" } shouldBe
            lettered
    }

    // A squiggle on a Korean page read alone as kana is no text of the page's, a read that rightly finds nothing: it is
    // kept, so the page read again asks it nothing more
    @Test
    fun `a mark read alone as no text of the page's is kept, and not asked again`() = runTest {
        val rows = mutableMapOf<String, String>()
        val cache = object : TranslationCacheRepository {
            override suspend fun get(keys: Collection<String>) = rows.filterKeys { it in keys }
            override suspend fun put(entries: Map<String, String>, chapter: CachedChapter?) = rows.putAll(entries)
            override suspend fun forget(
                keys: Collection<String>,
                chapters: Collection<CachedChapter>,
            ) = Unit
            override suspend fun clear() = rows.clear()
        }
        val storage = TranslationStorage(cache, mockk(relaxed = true), NoPendingCarries)
        val speech = TextBlock(Box(100, 100, 160, 400), listOf(Box(100, 100, 160, 400)), bubble = Box(80, 80, 180, 420))
        val mark = Box(400, 600, 430, 660)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "안녕하세요", "translation": "Hello"}, """ +
                """{"n": 2, "kind": "sound", "text": "느~", "translation": "Chirp"}]}""",
            """{"text": "ジ", "translation": "Alone"}""",
        )
        suspend fun run() = read(
            GatedImages(
                engine,
                SpendGate({ true }) { true },
                ImageAnswers(storage.session(), IMAGE_CHAPTER, "en", Long.MAX_VALUE, "reader", null, PaidRequests(), {
                    true
                }) { true },
            ),
            PageMode.RAW,
            from = "ko",
            blocks = listOf(speech, TextBlock(mark, listOf(mark))),
        )
        val _ = run()

        val again = run()

        again.joinToString { it.lettering } shouldBe "Hello"
        engine.readAgain shouldBe 1
    }

    // Two blocks read as one caption, each read alone: the copy's garbled answer is not stored, so Retry asks it again
    @Test
    fun `Retry asks again a copy whose read alone came back garbled`() = runTest {
        val rows = mutableMapOf<String, String>()
        val cache = object : TranslationCacheRepository {
            override suspend fun get(keys: Collection<String>) = rows.filterKeys { it in keys }
            override suspend fun put(entries: Map<String, String>, chapter: CachedChapter?) = rows.putAll(entries)
            override suspend fun forget(
                keys: Collection<String>,
                chapters: Collection<CachedChapter>,
            ) {
                val _ = rows.keys.removeAll(keys.toSet())
            }
            override suspend fun clear() = rows.clear()
        }
        val storage = TranslationStorage(cache, mockk(relaxed = true), NoPendingCarries)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "text": "懇請大家持續給予支持", "translation": "Please"}, """ +
                """{"n": 2, "text": "懇請大家持續給予支持", "translation": "Please"}]}""",
            """{"text": "懇請大家持續給予支持", "translation": "Please"}""",
            "{",
            """{"text": "快點", "translation": "Hurry"}""",
        )
        val asked = mutableListOf<String>()
        val counted = object : ReadsImages by engine {
            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String) =
                engine.askAboutImage(jpeg, prompt).also { asked += prompt.substringBefore(' ') }
        }
        val caption = Box(100, 100, 300, 300)
        val copy = Box(400, 400, 800, 440)
        suspend fun run() = read(
            GatedImages(
                counted,
                SpendGate({
                    true
                }) { true },
                ImageAnswers(storage.session(), IMAGE_CHAPTER, "en", Long.MAX_VALUE, "reader", null, PaidRequests(), {
                    true
                }) { true },
            ),
            PageMode.RAW,
            from = "zh",
            blocks = listOf(TextBlock(caption, listOf(Box(100, 100, 300, 120))), TextBlock(copy, listOf(copy))),
        )
        val _ = run()
        asked.clear()

        val again = run()

        (again.joinToString { it.lettering } to asked) shouldBe ("Please, Hurry" to listOf("Read"))
    }

    // A read alone that leaves its region without an answer is not kept, so Retry asks it again rather than replaying
    // it: a block answered blank read into a garbled reply, and text outside the blocks read alone still untranslated
    enum class Unanswered(val page: String, val first: String, val then: String, val lettered: String) {
        BLANK_BLOCK_GARBLED(
            """{"boxes": [{"n": 1, "text": "", "translation": ""}]}""",
            "I cannot read this",
            """{"text": "お前", "translation": "You"}""",
            "You",
        ),
        OUTSIDE_LEFT_UNTRANSLATED(
            """{"boxes": [{"n": 1, "text": "お前", "translation": "Tú"}], """ +
                """"outside": [{"box": [500, 600, 700, 700], "text": "ダメ", "translation": ""}]}""",
            """{"text": "ダメ", "translation": ""}""",
            """{"text": "ダメ", "translation": "No"}""",
            "Tú, No",
        ),
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Unanswered::class)
    fun `Retry asks again a region whose read alone left it unanswered`(case: Unanswered) = runTest {
        val rows = mutableMapOf<String, String>()
        val cache = object : TranslationCacheRepository {
            override suspend fun get(keys: Collection<String>) = rows.filterKeys { it in keys }
            override suspend fun put(entries: Map<String, String>, chapter: CachedChapter?) = rows.putAll(entries)
            override suspend fun forget(
                keys: Collection<String>,
                chapters: Collection<CachedChapter>,
            ) = Unit
            override suspend fun clear() = rows.clear()
        }
        val storage = TranslationStorage(cache, mockk(relaxed = true), NoPendingCarries)
        val engine = Numbered(case.page, case.first, case.then)
        val asked = mutableListOf<String>()
        val counted = object : ReadsImages by engine {
            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String) =
                engine.askAboutImage(jpeg, prompt).also { asked += prompt.substringBefore(' ') }
        }
        suspend fun run() = read(
            GatedImages(
                counted,
                SpendGate({
                    true
                }) { true },
                ImageAnswers(storage.session(), IMAGE_CHAPTER, "en", Long.MAX_VALUE, "reader", null, PaidRequests(), {
                    true
                }) { true },
            ),
            PageMode.RAW,
            blocks = BLOCKS.take(1),
        )
        val _ = run()
        asked.clear()

        val again = run()

        (again.joinToString { it.lettering } to asked) shouldBe (case.lettered to listOf("Read"))
    }

    /** A question that only refines what the page read answered: the start of its [prompt], and a page that asks it. */
    enum class Refining(val prompt: String, val mode: PageMode, val from: String, val page: String) {
        LETTERING_BOX(
            "This crop from a manga page has English lettering drawn over or beside",
            PageMode.OVERLAID,
            "ja",
            """{"regions": [{"box": [250, 100, 500, 200], "text": "x", "english": "BUBBLE. NOTE."}]}""",
        ),
        SIDE_NOTE(
            "This crop from a manga page has English lettering drawn over the original text",
            PageMode.OVERLAID,
            "ja",
            """{"regions": [{"box": [250, 100, 500, 200], "text": "x", "english": "BUBBLE. NOTE."}]}""",
        ),
        DRAWING_WHOLE(
            "This crop from a manga page shows lettering drawn",
            PageMode.RAW,
            "zh",
            """{"boxes": [{"n": 1, "text": "你好", "translation": "Hello"}, """ +
                """{"n": 2, "kind": "sign", "text": "中華民國", "translation": "ROC"}]}""",
        ),
        OUTSIDE_ANSWERED(
            "Read the Japanese",
            PageMode.RAW,
            "ja",
            """{"boxes": [{"n": 1, "text": "お前", "translation": "You"}], """ +
                """"outside": [{"box": [500, 600, 700, 700], "text": "ダメ", "translation": "No"}]}""",
        ),
        MARK_ANSWERED(
            "Read the Japanese",
            PageMode.RAW,
            "ko",
            """{"boxes": [{"n": 1, "text": "안녕하세요", "translation": "Hello"}, """ +
                """{"n": 2, "kind": "sound", "text": "느~", "translation": "Chirp"}]}""",
        ),

        // English still holding a few of the original's letters was paid for and is shown, so it stands too
        SIDE_NOTE_PART(
            SIDE_NOTE.prompt,
            PageMode.OVERLAID,
            "ja",
            """{"regions": [{"box": [250, 100, 500, 200], "text": "お前", "english": "BUBBLE. 前 NOTE."}]}""",
        ),
        DRAWING_PART(
            DRAWING_WHOLE.prompt,
            PageMode.RAW,
            "zh",
            """{"boxes": [{"n": 1, "text": "你好", "translation": "Hello"}, """ +
                """{"n": 2, "kind": "sign", "text": "中華民國", "translation": "ROC 國"}]}""",
        ),
        BLOCK_PART(
            "Read the Japanese",
            PageMode.RAW,
            "ja",
            """{"boxes": [{"n": 1, "text": "お前", "translation": "You 前"}]}""",
        ),
        OUTSIDE_PART(
            "Read the Japanese",
            PageMode.RAW,
            "ja",
            """{"boxes": [{"n": 1, "text": "お前", "translation": "You"}], """ +
                """"outside": [{"box": [500, 600, 700, 700], "text": "ダメ", "translation": "No ダメ"}]}""",
        ),
    }

    // The page's first reading stands whatever the reply, so a reply paid for is kept until Translate again; one with
    // nothing in it can be a passing fault, so it is asked again
    @ParameterizedTest(name = "{0} answered \"{1}\": asked again on Retry {2}")
    @CsvSource(
        "LETTERING_BOX, I cannot read this, false",
        "LETTERING_BOX, '', true",
        "LETTERING_BOX, '  ', true",
        "SIDE_NOTE, I cannot read this, false",
        "SIDE_NOTE, '', true",
        "DRAWING_WHOLE, I cannot read this, false",
        "DRAWING_WHOLE, '', true",
        "OUTSIDE_ANSWERED, I cannot read this, false",
        "OUTSIDE_ANSWERED, '', true",
        "OUTSIDE_ANSWERED, '  ', true",
        "MARK_ANSWERED, I cannot read this, false",
        "MARK_ANSWERED, '', true",
        "SIDE_NOTE_PART, I cannot read this, false",
        "DRAWING_PART, I cannot read this, false",
        "BLOCK_PART, I cannot read this, false",
        "BLOCK_PART, '', true",
        "OUTSIDE_PART, I cannot read this, false",
    )
    fun `a question that only refines the page read is paid for again on Retry only where its reply was empty`(
        case: Refining,
        reply: String,
        again: Boolean,
    ) = runTest {
        val storage = TranslationStorage(MemoryTranslationCache(), mockk(relaxed = true), NoPendingCarries)
        var asked = 0
        val engine = object : ReadsImages {
            override val boxes = BoxStyle.XY_1000
            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String) = when {
                prompt.startsWith(case.prompt) -> reply.also { asked++ }
                prompt.startsWith(
                    Refining.LETTERING_BOX.prompt,
                ) -> """{"english": "BUBBLE.", "box": [0, 0, 500, 500]}"""
                else -> case.page
            }
        }
        val speech = TextBlock(Box(100, 100, 160, 400), listOf(Box(100, 100, 160, 400)), bubble = Box(80, 80, 180, 420))
        val mark = Box(400, 600, 430, 660)
        suspend fun run() = read(
            GatedImages(
                engine,
                SpendGate({ true }) { true },
                ImageAnswers(storage.session(), IMAGE_CHAPTER, "en", Long.MAX_VALUE, "reader", null, PaidRequests(), {
                    true
                }) { true },
            ),
            case.mode,
            lines = listOf(Box(200, 280, 440, 310), Box(380, 320, 440, 400)),
            from = case.from,
            blocks = listOf(speech, TextBlock(mark, listOf(mark))),
        ).map { it.lettering }
        val first = run()
        (asked > 0) shouldBe true
        asked = 0

        run() shouldBe first

        (asked > 0) shouldBe again
    }

    /**
     * A question about a region the page read gave no English: the start of its [prompt], a page that leaves the region
     * so, what the question answers in the end, and the English then shown.
     */
    enum class Unshown(
        val prompt: String,
        val page: String,
        val answer: String,
        val shown: String,
        val mode: PageMode = PageMode.RAW,
    ) {
        DRAWING_BOX(
            "This crop from a manga page shows lettering drawn",
            DRAWN_PAGE,
            """{"box": [200, 284, 327, 819], "text": "天魔殿大門", "translation": "Demon Hall Gate"}""",
            "Demon Hall Gate, Hello",
        ),
        DRAWING_ALONE(
            "Transcribe",
            DRAWN_PAGE,
            """{"original": "天魔殿大門", "translation": "Demon Hall Gate"}""",
            "Demon Hall Gate, Hello",
        ),
        TEXT_BOX(
            "This crop from a manga page shows the text",
            """{"boxes": [{"n": 1, "kind": "caption", "text": "天魔殿大門前の広場にて候", "translation": ""}, """ +
                """{"n": 2, "kind": "speech", "text": "こんにちは", "translation": "Hello"}]}""",
            """{"box": [200, 284, 327, 819]}""",
            ", Hello",
        ),
        SIDE_NOTE(
            "This crop from a manga page has English lettering drawn over the original text",
            """{"regions": [{"box": [250, 100, 500, 200], "text": "お前", "english": ""}]}""",
            """{"red": {"original": true, "english": "NOTE."}, "blue": {"original": true, "english": "BUBBLE."}}""",
            "BUBBLE., NOTE.",
            PageMode.OVERLAID,
        ),
    }

    // Kept, a reply that gave the region nothing would be replayed on every Retry while the region holds the page back
    @ParameterizedTest(name = "{0} answered {1}")
    @CsvSource(
        delimiter = '|',
        value = [
            "DRAWING_BOX | I cannot read this",
            "DRAWING_BOX | {\"text\": \"天魔殿大門\", \"translation\": \"Demon Hall Gate\"}",
            // A box that misses the drawing
            "DRAWING_BOX | {\"box\": [900,900,950,950], \"text\": \"天魔殿大門\", \"translation\": \"Demon Hall Gate\"}",
            "DRAWING_ALONE | I cannot read this",
            // Fewer characters than the page read, so it is no reading of the whole drawing
            "DRAWING_ALONE | {\"original\": \"門\", \"translation\": \"Gate\"}",
            "DRAWING_ALONE | {\"original\": \"\", \"translation\": \"\"}",
            "DRAWING_ALONE | {\"original\": \"天魔殿大門\", \"translation\": \"\"}",
            "TEXT_BOX | I cannot read this",
            "TEXT_BOX | {\"box\": [900,900,950,950]}",
            "SIDE_NOTE | I cannot read this",
            "SIDE_NOTE | {\"red\": {\"original\": true, \"english\": \"\"}, \"blue\": {\"original\": true, \"english\": \"\"}}",
        ],
    )
    fun `a useless reply about a region with no English is asked again on Retry, and a good one shown`(
        case: Unshown,
        useless: String,
    ) = runTest {
        val storage = TranslationStorage(MemoryTranslationCache(), mockk(relaxed = true), NoPendingCarries)
        var asked = 0
        var answers = false
        val engine = object : ReadsImages {
            override val boxes = BoxStyle.XY_1000
            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String) = when {
                prompt.startsWith(case.prompt) -> (if (answers) case.answer else useless).also { asked++ }
                prompt.startsWith("This crop from a manga page shows lettering drawn") ->
                    """{"box": [200, 284, 327, 819], "text": "天魔殿大門", "translation": ""}"""
                prompt.startsWith("This manga page has numbered") || case.mode == PageMode.OVERLAID -> case.page
                // Read alone from its own box, it stays untranslated
                else -> """{"text": "天魔殿", "translation": ""}"""
            }
        }
        val columns = (0 until 6).map { Box(440 + 30 * it, 910, 452 + 30 * it, 1150) }
        suspend fun run() = read(
            GatedImages(
                engine,
                SpendGate({ true }) { true },
                ImageAnswers(storage.session(), IMAGE_CHAPTER, "en", Long.MAX_VALUE, "reader", null, PaidRequests(), {
                    true
                }) { true },
            ),
            case.mode,
            lines = listOf(Box(200, 280, 440, 310), Box(380, 320, 440, 400)),
            blocks = listOf(
                TextBlock(Box(80, 160, 120, 290), listOf(Box(80, 160, 120, 290))),
                TextBlock(Box(440, 910, 602, 1150), columns, bubble = Box(420, 890, 622, 1170)),
            ),
        ).joinToString { it.lettering }
        val _ = run()
        (asked > 0) shouldBe true
        asked = 0
        answers = true

        val shown = run()

        (asked > 0) to shown shouldBe (true to case.shown)
    }

    // The first crop's box is no use itself, but runs to its edge, so the lettering goes on past it
    @Test
    fun `a drawing with no English whose box runs to the crop's edge is asked about from a wider one`() = runTest {
        val found = ArrayDeque(listOf("[900, 900, 1000, 1000]", "[104, 144, 174, 422]"))
        val engine = object : ReadsImages {
            override val boxes = BoxStyle.XY_1000
            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String) = when {
                prompt.startsWith("This crop from a manga page shows lettering drawn") ->
                    """{"box": ${found.removeFirst()}, "text": "天魔殿大門", "translation": "Demon Hall Gate"}"""
                prompt.startsWith("This manga page has numbered") -> DRAWN_PAGE
                else -> """{"text": "天魔殿", "translation": ""}"""
            }
        }
        val columns = (0 until 6).map { Box(440 + 30 * it, 910, 452 + 30 * it, 1150) }

        val shown = read(
            engine.questions(),
            PageMode.RAW,
            blocks = listOf(
                TextBlock(Box(80, 160, 120, 290), listOf(Box(80, 160, 120, 290))),
                TextBlock(Box(440, 910, 602, 1150), columns, bubble = Box(420, 890, 622, 1170)),
            ),
        )

        shown.map { it.lettering } shouldBe listOf("Demon Hall Gate", "Hello")
    }

    // The series' names reach the numbered read and a block read again alone; only a read that learns asks for the
    // names it met, and keeps those whose spelling is in the text it read
    @ParameterizedTest(name = "learns {0}")
    @CsvSource("true", "false")
    fun `a raw page's read is told the series' names and learns those it meets`(learns: Boolean) = runTest {
        val engine = Asked(
            """{"boxes": [{"n": 1, "text": "상원 형", "translation": ""}], "names": [""" +
                """{"source": "상원", "target": "Sangwon", "kind": "character"}, """ +
                """{"source": "철수", "target": "Cheolsu", "kind": "character"}], "text": "", "translation": ""}""",
        )
        var met: Pair<List<String>, List<String>>? = null
        val learn: (suspend (List<LearnedName>, List<String>, Set<String>) -> Unit)? =
            if (learns) {
                { names, texts, _ -> met = names.map { it.source } to texts }
            } else {
                null
            }

        val names = PageNames(listOf(GlossaryTerm("민철", "Mincheol")))
        PageReader(engine.questions(), { emptyList() }, { BLOCKS.take(1) }, { names }, learn, "en")
            .read(Sheet(), PageMode.RAW, "ko", "English")

        val (numbered, alone) = engine.prompts
        numbered.contains("민철 = Mincheol") shouldBe true
        alone.contains("민철 = Mincheol") shouldBe true
        numbered.contains("keeping every name and form of address") shouldBe true
        alone.contains("keeping every name and form of address") shouldBe true
        numbered.contains("\"names\"") shouldBe learns
        met shouldBe if (learns) listOf("상원") to listOf("상원 형") else null
    }

    // A model copies a name it is told into a box it cannot read, so a box read alone is told a learned one only where
    // the page read it there
    @Test
    fun `a box read alone is told the learned names its first reading holds`() = runTest {
        val engine = Asked(
            """{"boxes": [{"n": 1, "text": "상원 형", "translation": ""}, {"n": 2, "text": "", "translation": ""}], """ +
                """"text": "", "translation": ""}""",
        )
        val names = PageNames(listOf("상원" to "Sangwon", "민철" to "Mincheol").map { learned(it.first, it.second) })

        PageReader(engine.questions(), { emptyList() }, { BLOCKS.take(2) }, { names }, to = "en")
            .read(Sheet(), PageMode.RAW, "ko", "English")

        engine.prompts.map { listOf("상원 = Sangwon" in it, "민철 = Mincheol" in it) } shouldBe
            listOf(listOf(true, true), listOf(true, false), listOf(false, false))
    }

    @Test
    fun `a mark over the art checked alone is told the learned names its first reading holds`() = runTest {
        val speech = Box(100, 100, 160, 400)
        val mark = Box(400, 600, 430, 660)
        val blocks = listOf(
            TextBlock(speech, listOf(speech), bubble = Box(80, 80, 180, 420)),
            TextBlock(mark, listOf(mark)),
        )
        val engine = Asked(
            """{"boxes": [{"n": 1, "text": "안녕하세요", "translation": "Hello"}, """ +
                """{"n": 2, "kind": "sound", "text": "상원", "translation": "Sangwon"}], """ +
                """"text": "상원", "translation": "Sangwon"}""",
        )
        val names = PageNames(listOf("상원" to "Sangwon", "민철" to "Mincheol").map { learned(it.first, it.second) })

        PageReader(engine.questions(), { emptyList() }, { blocks }, { names }, to = "en")
            .read(Sheet(), PageMode.RAW, "ko", "English")

        engine.prompts.map { listOf("상원 = Sangwon" in it, "민철 = Mincheol" in it) } shouldBe
            listOf(listOf(true, true), listOf(true, false))
    }

    // The names listed are in no question's key, so listing fewer of them pays for nothing again
    @Test
    fun `a page and its boxes read under one list of names are not asked again under another`() = runTest {
        val rows = mutableMapOf<String, String>()
        val cache = object : TranslationCacheRepository {
            override suspend fun get(keys: Collection<String>) = rows.filterKeys { it in keys }
            override suspend fun put(entries: Map<String, String>, chapter: CachedChapter?) = rows.putAll(entries)
            override suspend fun forget(keys: Collection<String>, chapters: Collection<CachedChapter>) = Unit
            override suspend fun clear() = rows.clear()
        }
        val storage = TranslationStorage(cache, mockk(relaxed = true), NoPendingCarries)
        val engine = Asked(
            """{"boxes": [{"n": 1, "text": "상원 형", "translation": ""}], "text": "상원 형", "translation": "Hyung"}""",
        )
        suspend fun lettered(vararg terms: GlossaryTerm): List<String> {
            val answers = ImageAnswers(
                storage.session(),
                IMAGE_CHAPTER,
                "en",
                Long.MAX_VALUE,
                "reader",
                null,
                PaidRequests(),
                { true },
            ) { true }
            val asked = GatedImages(engine, SpendGate({ true }) { true }, answers)
            return PageReader(asked, { emptyList() }, { BLOCKS.take(1) }, { PageNames(terms.toList()) }, to = "en")
                .read(Sheet(), PageMode.RAW, "ko", "English").map { it.lettering }
        }

        val first = lettered(learned("상원", "Sangwon"), GlossaryTerm("안녕!", "Hi!"))
        val asked = engine.prompts.size
        val second = lettered()

        (first to second) shouldBe (listOf("Hyung") to listOf("Hyung"))
        (asked to engine.prompts.size) shouldBe (2 to 2)
    }

    private fun learned(source: String, target: String) = GlossaryTerm(source, target, learned = true)

    @Test
    fun `a numbered read answered garbled is asked for once more`() = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"boxes": [{"n": 1, "text": "ア", "translation": "Hola"}""",
            """{"boxes": [{"n": 1, "text": "ア", "translation": "Hola"}]}""",
        )

        read(engine, PageMode.RAW, blocks = BLOCKS.take(1)).single().lettering shouldBe "Hola"
    }

    @Test
    fun `a numbered read answered garbled is not kept, so Retry asks twice afresh`() = runTest {
        val rows = mutableMapOf<String, String>()
        val cache = object : TranslationCacheRepository {
            override suspend fun get(keys: Collection<String>) = rows.filterKeys { it in keys }
            override suspend fun put(entries: Map<String, String>, chapter: CachedChapter?) = rows.putAll(entries)
            override suspend fun forget(
                keys: Collection<String>,
                chapters: Collection<CachedChapter>,
            ) {
                val _ = rows.keys.removeAll(keys.toSet())
            }
            override suspend fun clear() = rows.clear()
        }
        val storage = TranslationStorage(cache, mockk(relaxed = true), NoPendingCarries)
        val engine = Engine(
            BoxStyle.XY_1000,
            "not json",
            "not json",
            "not json",
            """{"boxes": [{"n": 1, "text": "ア", "translation": "Hola"}]}""",
        )
        suspend fun run() = read(
            GatedImages(
                engine,
                SpendGate({
                    true
                }) { true },
                ImageAnswers(storage.session(), IMAGE_CHAPTER, "en", Long.MAX_VALUE, "reader", null, PaidRequests(), {
                    true
                }) { true },
            ),
            PageMode.RAW,
            blocks = BLOCKS.take(1),
        )
        val _ = runCatching { run() }

        run().single().lettering shouldBe "Hola"
    }

    // Each region lettered on a scanlated page is asked about again alone, so a runaway list would be a request apiece
    @ParameterizedTest(name = "{0} regions, twice: read {1}")
    @CsvSource("100, true", "101, false")
    fun `a page answered with more regions than a page holds reads as garbled`(
        count: Int,
        readable: Boolean,
    ) = runTest {
        val regions = List(count) { """{"box": [250, 100, 500, 200], "text": "x", "english": ""}""" }
        val answer = regions.joinToString(", ", """{"regions": [""", "]}")

        runCatching { read(Engine(BoxStyle.XY_1000, answer, answer)) }.isSuccess shouldBe readable
    }

    // Cut inside its second region, a bare list reads as the pieces it holds whole, which name no list
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        cut in its second item | [{"box": [250, 100, 500, 200], "text": "x", "english": ""}, {"box": [1
        cut in its third       | [{"box": [250, 100, 500, 200]}, {"box": [1, 1, 9, 9], "text": "y"}, {"b""",
    )
    fun `a bare list of regions cut off is no page without text`(case: String, answer: String) = runTest {
        runCatching { read(Engine(BoxStyle.XY_1000, answer, answer)) }.isSuccess shouldBe false
    }

    @Test
    fun `an answer naming nothing at all is a page without text`() = runTest {
        read(Engine(BoxStyle.XY_1000, "{}")) shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(PageMode::class)
    fun `a page read answered garbled twice fails the page as an unreadable answer`(mode: PageMode) = runTest {
        val engine = Engine(BoxStyle.XY_1000, "not json", "not json")

        shouldThrow<TranslationFailure> { read(engine, mode, blocks = BLOCKS.take(1)) }
            .code shouldBe ErrorCode.BAD_ANSWER
    }

    // The last try is the one the page ended on
    @ParameterizedTest(name = "{0}, charging {1}: {2} then {3} is {4}, asked {5}")
    @CsvSource(
        "RAW, false, !CUT_OFF, !CUT_OFF, CUT_OFF, 2",
        "OVERLAID, false, !CUT_OFF, !CUT_OFF, CUT_OFF, 2",
        "RAW, false, garbled, !CUT_OFF, CUT_OFF, 2",
        "RAW, false, !CUT_OFF, garbled, BAD_ANSWER, 2",
        "RAW, true, !CUT_OFF, unasked, CUT_OFF, 1",
        "OVERLAID, true, !CUT_OFF, unasked, CUT_OFF, 1",
        "RAW, true, garbled, unasked, BAD_ANSWER, 1",
    )
    fun `a page read that comes to nothing fails as its last try did`(
        mode: PageMode,
        charging: Boolean,
        first: String,
        second: String,
        code: ErrorCode,
        times: Int,
    ) = runTest {
        val left = ArrayDeque(listOf(first, second))
        val engine = object : ReadsImages {
            override val boxes = BoxStyle.XY_1000

            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String {
                val reply = left.removeFirst()
                if (reply.startsWith("!")) throw TranslationFailure(reply, ErrorCode.valueOf(reply.drop(1)))
                return reply
            }
        }
        val storage = TranslationStorage(MemoryTranslationCache(), mockk(relaxed = true), NoPendingCarries)
        val answers = ImageAnswers(
            storage.session(),
            IMAGE_CHAPTER,
            "es",
            Long.MAX_VALUE,
            "reader",
            null,
            PaidRequests(),
            { true },
        ) { !charging }
        val gated = GatedImages(engine, SpendGate({ true }) { true }, answers)

        shouldThrow<TranslationFailure> { read(gated, mode, blocks = BLOCKS.take(1)) }.code shouldBe code
        (2 - left.size) shouldBe times
    }

    // An engine answering in pixels answers in the image it scaled to, so the page goes no larger than that
    @ParameterizedTest(name = "{0}")
    @CsvSource("PIXELS, 1568, 1150000", "XY_1000, 2100, 3000000", "YX_1000, 2100, 3000000")
    fun `a numbered page is sent at the size the engine's boxes are read in`(
        style: BoxStyle,
        side: Int,
        pixels: Int,
    ) = runTest {
        val page = Sheet()
        val engine = Engine(style, """{"boxes": [{"n": 1, "text": "ア", "translation": "Hola"}]}""")

        read(engine, PageMode.RAW, page = page, blocks = BLOCKS.take(1))

        page.numberedAt shouldBe (side to pixels)
    }

    // The sign's block has one line [glyph] wide; the bubble's six small lines set the page's glyph at 12
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        big sign of three characters    | sign    | 天魔殿 | 40 | art    | true
        big caption on the art, a logo  | caption | 天魔殿 | 40 | art    | true
        big caption in a bubble         | caption | 天魔殿 | 40 | bubble | false
        big sign in a bubble            | sign    | 天魔殿 | 40 | bubble | false
        big sign in a walled balloon    | sign    | 天魔殿 | 40 | walled | false
        big caption in a walled box     | caption | 天魔殿 | 40 | walled | false
        answered as speech              | speech  | 天魔殿 | 40 | art    | false
        two characters, a sound more often | sign | 魔殿   | 40 | art    | false
        glyphs near the page's own      | sign    | 天魔殿 | 12 | art    | false""",
    )
    fun `big lettering answered as a sign or a caption on the art is left as drawn into the scene`(
        case: String,
        kind: String,
        sign: String,
        glyph: Int,
        place: String,
        drawing: Boolean,
    ) = runTest {
        val blocks = listOf(
            TextBlock(
                Box(80, 160, 80 + glyph, 290),
                listOf(Box(80, 160, 80 + glyph, 290)),
                bubble = Box(60, 140, 140, 310).takeIf { place == "bubble" },
                paper = Paper(Box(60, 140, 140, 310), isBalloon = true).takeIf { place == "walled" },
            ),
            TextBlock(
                Box(440, 910, 602, 1150),
                (0 until 6).map { Box(440 + 30 * it, 910, 452 + 30 * it, 1150) },
                bubble = Box(420, 890, 622, 1170),
            ),
        )
        // A short block on the art not left as drawn is read alone, as itself
        val engine = Numbered(
            """{"boxes": [{"n": 1, "kind": "$kind", "text": "$sign", "translation": "Demon Hall"}, """ +
                """{"n": 2, "kind": "speech", "text": "こんにちは", "translation": "Hello"}]}""",
            """{"text": "$sign", "translation": "Demon Hall"}""",
        )

        val read = read(engine, PageMode.RAW, blocks = blocks)

        (read.first().drawing to read.last().drawing) shouldBe (drawing to false)
    }

    // Three lines of speech 24 px thick under four of furigana, whose 10 px pull the median of them all down to 17
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "a shout under 1.4 times the speech, 30, 130, 魔殿門, false",
        "a sign over it, 40, 130, 魔殿門, true",
        "small print beside the speech, 80, 16, 中華民國, true",
    )
    fun `furigana does not shrink the text a sign is measured against`(
        case: String,
        width: Int,
        height: Int,
        text: String,
        drawing: Boolean,
    ) = runTest {
        val sign = Box(80, 160, 80 + width, 160 + height)
        val speech = (0 until 3).map { Box(440 + 40 * it, 910, 464 + 40 * it, 1150) }
        val furigana = (0 until 4).map { Box(464, 910 + 30 * it, 474, 930 + 30 * it) }
        val engine = Numbered(
            """{"boxes": [{"n": 1, "kind": "sign", "text": "$text", "translation": "Demon Hall"}, """ +
                """{"n": 2, "kind": "speech", "text": "こんにちは", "translation": "Hello"}]}""",
            """{"text": "$text", "translation": "Demon Hall"}""",
        )

        val read = read(
            engine,
            PageMode.RAW,
            blocks = listOf(
                TextBlock(sign, listOf(sign)),
                TextBlock(Box(440, 910, 544, 1150), speech + furigana, bubble = Box(420, 890, 622, 1170)),
            ),
        )

        read.first().drawing shouldBe drawing
    }

    // Two captions joined across a bubble answered as no text, which is read alone as no answer read its bubble
    @Test
    fun `a join whose box takes in a bubble read alone is refused, so its text is lettered once`() = runTest {
        val bubble = Box(240, 90, 310, 310)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "with": [3], "kind": "caption", "text": "アウ", "translation": "Hola adios"}, """ +
                """{"n": 2, "kind": "none", "text": ""}, """ +
                """{"n": 3, "with": [1], "kind": "caption", "text": "", "translation": ""}]}""",
            """{"text": "アアアア", "translation": "Hola"}""",
            """{"text": "イイイイ", "translation": "Hey"}""",
            """{"text": "ウウウウ", "translation": "Adios"}""",
        )
        val boxes = listOf(Box(100, 100, 150, 300), Box(250, 100, 300, 300), Box(400, 100, 450, 300))

        val read = read(
            engine,
            PageMode.RAW,
            blocks = boxes.mapIndexed { i, it -> TextBlock(it, listOf(it), bubble = bubble.takeIf { i == 1 }) },
        )

        read.map { it.lettering to it.box } shouldBe
            listOf("Hola", "Hey", "Adios").zip(boxes.map { it.onPage(720, 1500) })
    }

    // The middle one is a bubble's, answered as no text (so read alone where the page can be) or as its own. The join
    // answered both captions; each read alone replies in turn, { being garbled and ! a failure
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        Latin letters, the middle one no text  | fr |     |                | Hola adios@0-2
        Latin letters, the middle one answered | fr | Hey |                | Hola adios@0, Hey@1
        both garbled                           | ja |     | {/イイイイ/{        | Hola adios@0, Oye@1
        the first alone garbled                | ja |     | {/イイイイ/ウウウウ     | Hola adios@0, Oye@1, Oye@2
        the second alone garbled               | ja |     | アアアア/イイイイ/{     | Oye@0, Oye@1, Hola adios@2
        both declined                          | ja |     | !DECLINED/イイイイ/!DECLINED | Hola adios@0, Oye@1
        both read as no text                   | ja |     | -/イイイイ/-        | Hola adios@0, Oye@1
        one read as no text                    | ja |     | アアアア/イイイイ/-     | Oye@0, Oye@1, Hola adios@2
        all garbled                            | ja |     | {/{/{          | Hola adios@0""",
    )
    fun `a refused join keeps its own answer, lettered once, where a block of it read alone has none`(
        case: String,
        from: String,
        middle: String?,
        alone: String?,
        regions: String,
    ) = runTest {
        val replies = alone.orEmpty().split('/').filter(String::isNotEmpty).map {
            when {
                it == "-" -> """{"text": "", "translation": ""}"""
                it[0] in "{!" -> it
                else -> """{"text": "$it", "translation": "Oye"}"""
            }
        }
        val second = middle?.let { """"kind": "speech", "text": "イ", "translation": "$it"""" } ?: """"kind": "none""""

        val read = read(
            Numbered(captionsAround(second), *replies.toTypedArray()),
            PageMode.RAW,
            from = from,
            blocks = AROUND,
        )

        val named = AROUND.mapIndexed { i, it -> it.box.onPage(720, 1500) to "$i" }.toMap()
        read.joinToString { "${it.lettering}@${named[it.box] ?: "0-2"}" } shouldBe regions
    }

    // The mark between them read as no text, or as a stray stroke, says nothing of its own, so the join is lettered over
    // all three
    @ParameterizedTest(name = "the mark read alone as {0}")
    @ValueSource(strings = ["", "一"])
    fun `a refused join is lettered round a mark its own read finds no text in`(heard: String) = runTest {
        val mark = """{"text": "ウ", "translation": ""}"""
        val page = captionsAround(""""kind": "sfx", "text": "ウ", "translation": """"")
        val engine = Numbered(page, mark, "{", """{"text": "$heard", "translation": ""}""", "{")

        val read = read(engine, PageMode.RAW, blocks = AROUND.map { TextBlock(it.box, listOf(it.box)) })

        read.map { it.lettering to it.box } shouldBe
            listOf("Hola adios" to Box(100, 100, 450, 300).onPage(720, 1500))
    }

    // The detector found the middle of a sign, read alone as nothing; asked for the whole of it, the engine reads it
    @ParameterizedTest
    @ValueSource(strings = ["sign", "caption"])
    fun `a sign found empty and then read whole is lettered in what it was read as`(kind: String) = runTest {
        val engine = object : ReadsImages {
            override val boxes = BoxStyle.XY_1000
            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String) = when {
                prompt.startsWith("This manga page has numbered") ->
                    """{"boxes": [{"n": 1, "kind": "$kind", "text": "天魔殿大", "translation": ""}, """ +
                        """{"n": 2, "kind": "speech", "text": "こんにちは", "translation": "Hello"}]}"""
                prompt.startsWith("This crop from a manga page shows lettering drawn") ->
                    """{"box": [500, 400, 950, 720], "text": "天魔殿大門", "translation": "Demon Hall Gate"}"""
                prompt.startsWith("Transcribe") -> """{"original": "天魔殿大門", "translation": "Demon Hall Gate"}"""
                else -> """{"text": "", "translation": ""}"""
            }
        }
        val sign = List(3) { Box(440 + 60 * it, 910, 480 + 60 * it, 1150) }
        val speech = List(7) { Box(80 + 20 * it, 160, 95 + 20 * it, 290) }
        val blocks = listOf(
            TextBlock(Box(440, 910, 602, 1150), sign),
            TextBlock(Box(80, 160, 230, 290), speech, bubble = Box(70, 150, 240, 300)),
        )

        val read = read(engine, PageMode.RAW, blocks = blocks)

        read.map { it.lettering to it.foundEmpty } shouldBe listOf("Demon Hall Gate" to false, "Hello" to false)
    }

    // Three blocks holding [SAME], the first with no English of its own however its own read ends: found empty, or
    // garbled, when it still holds the page back
    private fun saysNothing(read: List<PageRegion>, garbled: Boolean) = assertSoftly(read) {
        read.map { it.lettering } shouldContain "Paid"
        read.count { it.lettering.isBlank() && MissedText.isLeftOut(it, "es") } shouldBe if (garbled) 1 else 0
        read.count { it.foundEmpty } shouldBe if (garbled) 0 else 1
    }

    private fun ends(garbled: Boolean) = if (garbled) "{" else NOTHING

    // [box] full of small lettering, so it holds its text and is asked for no wider box
    private fun lettered(box: Box, bubble: Box? = null) = TextBlock(
        box,
        (box.left until box.right step 20).map { Box(it, box.top, it + 20, box.bottom) },
        bubble = bubble,
    )

    @ParameterizedTest(name = "its own read garbled: {0}")
    @ValueSource(booleans = [true, false])
    fun `a refused join is lettered though a line with no English holds the same text`(garbled: Boolean) = runTest {
        val far = Box(400, 900, 450, 1100)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "with": [2], "kind": "speech", "text": "$SAME", "translation": "Paid"}, """ +
                """{"n": 2, "kind": "none", "text": "", "translation": ""}, """ +
                """{"n": 3, "kind": "speech", "text": "$SAME", "translation": ""}]}""",
            "{",
            NOTHING,
            ends(garbled),
        )
        val blocks = listOf(Box(100, 100, 150, 300), Box(250, 100, 300, 300))
            .map { TextBlock(it, listOf(it), bubble = it.grown(10, within = Box(0, 0, 720, 1500))) }

        saysNothing(read(engine, PageMode.RAW, blocks = blocks + TextBlock(far, listOf(far))), garbled)
    }

    @ParameterizedTest(name = "its own read garbled: {0}")
    @ValueSource(booleans = [true, false])
    fun `a blank block's own answer stays beside a line of its text with no English`(garbled: Boolean) = runTest {
        val (line, beside) = Box(100, 100, 200, 300) to Box(190, 100, 290, 300)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "kind": "speech", "text": "$SAME", "translation": ""}, """ +
                """{"n": 2, "kind": "none", "text": "", "translation": ""}]}""",
            ends(garbled),
            """{"text": "$SAME", "translation": "Paid"}""",
            ends(garbled),
        )
        val blocks = listOf(lettered(line), lettered(beside, bubble = beside))

        val read = read(engine, PageMode.RAW, blocks = blocks)

        // Found empty, the line is said by the block beside it, which has English
        read.map { it.lettering } shouldBe if (garbled) listOf("", "Paid") else listOf("Paid")
        read.any { MissedText.isLeftOut(it, "es") } shouldBe garbled
    }

    // Listed again outside the boxes, or on a block far too short for it, each read alone in its place
    @Test
    fun `text listed again outside the boxes is kept beside its block with no English`() = runTest {
        val block = Box(100, 100, 200, 300)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "kind": "speech", "text": "$SAME", "translation": ""}], """ +
                """"outside": [{"box": [600, 600, 800, 800], "text": "$SAME", "translation": "Paid"}]}""",
            NOTHING,
            """{"text": "$SAME", "translation": "Paid"}""",
        )

        saysNothing(read(engine, PageMode.RAW, blocks = listOf(lettered(block))), garbled = false)
    }

    @Test
    fun `a line answered on a block too short for it is kept where the block holding it has no English`() = runTest {
        val (short, line) = Box(600, 900, 620, 920) to Box(100, 100, 200, 300)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "kind": "speech", "text": "$SAME", "translation": ""}, """ +
                """{"n": 2, "kind": "speech", "text": "$SAME", "translation": "Paid"}]}""",
        )
        val blocks = listOf(lettered(line), TextBlock(short, listOf(short)))

        saysNothing(read(engine, PageMode.RAW, blocks = blocks), garbled = false)
    }

    // Its copy, on a block far too short for it or listed outside the boxes, waits for the bubble's own read and goes
    @Test
    fun `a bubble its own read answers is lettered once, its copy asked nothing`() = runTest {
        val (short, line) = Box(600, 900, 620, 920) to Box(100, 100, 200, 300)
        val bubble = lettered(line, bubble = line)
        val unanswered = """{"n": 1, "kind": "speech", "text": "$SAME", "translation": ""}"""
        val sliver = """{"n": 2, "kind": "speech", "text": "$SAME", "translation": "Paid"}"""
        val outside = """{"box": [600, 600, 800, 800], "text": "$SAME", "translation": "Paid"}"""
        for ((page, blocks) in listOf(
            """{"boxes": [$unanswered, $sliver]}""" to listOf(bubble, TextBlock(short, listOf(short))),
            """{"boxes": [$unanswered], "outside": [$outside]}""" to listOf(bubble),
        )) {
            // A character apart from the page read's, as two readings of one line often are
            for (own in listOf(SAME, "あやゆよお")) {
                val engine = Numbered(page, """{"text": "$own", "translation": "Its own"}""")

                val read = read(engine, PageMode.RAW, blocks = blocks)

                (read.map { it.lettering to it.box } to engine.readAgain) shouldBe
                    (listOf("Its own" to line.onPage(720, 1500)) to 1)
            }
        }
    }

    // [own] the bubble's own read, [beside] a line far from both; the rest reads as nothing alone
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "a second copy goes with the first, '', あやゆよわ, 600 940 620 960, Second, Paid",
        "a near line elsewhere is another, '', あやゆよお, 400 1100 500 1300, Near, Near/Paid",
        "the bubble read as more, あやゆよわかきくけこさし, かかかかか, 400 1100 500 1300, Far, Its own/Far",
    )
    fun `a copy goes only where its line is said`(
        case: String,
        own: String,
        beside: String,
        at: String,
        english: String,
        lines: String,
    ) = runTest {
        val (left, top, right, bottom) = at.split(" ").map { it.toInt() }
        val (short, line, third) = listOf(
            Box(600, 900, 620, 920),
            Box(100, 100, 200, 300),
            Box(left, top, right, bottom),
        )
        val replies = if (own.isEmpty()) emptyArray() else arrayOf("""{"text": "$own", "translation": "Its own"}""")
        val engine = Numbered(
            """{"boxes": [{"n": 1, "kind": "speech", "text": "$SAME", "translation": ""}, """ +
                """{"n": 2, "kind": "speech", "text": "$SAME", "translation": "Paid"}, """ +
                """{"n": 3, "kind": "speech", "text": "$beside", "translation": "$english"}]}""",
            *replies,
        )
        val blocks = listOf(lettered(line, bubble = line), TextBlock(short, listOf(short)), lettered(third))

        val read = read(engine, PageMode.RAW, blocks = blocks)

        read.map { it.lettering }.filter { it.isNotEmpty() } shouldBe lines.split("/")
    }

    // A sign's copy too small for its text is a note, as any small print is; one with no English of its own is nothing
    @Test
    fun `a copy lettered in the end is as any region answered so`() = runTest {
        val (short, line) = Box(600, 900, 620, 920) to Box(100, 100, 200, 300)
        val blocks = listOf(lettered(line, bubble = line), TextBlock(short, listOf(short)))
        for ((english, ends) in listOf("Paid" to listOf(false, true), "" to listOf(false))) {
            val engine = Numbered(
                """{"boxes": [{"n": 1, "kind": "speech", "text": "$SAME", "translation": ""}, """ +
                    """{"n": 2, "kind": "sign", "text": "$SAME", "translation": "$english"}]}""",
            )

            read(engine, PageMode.RAW, blocks = blocks).map { it.drawing } shouldBe ends
        }
    }

    // Most often invented over the art, so its own read decides, as for any such text, and no more are read than those
    @ParameterizedTest(name = "beside {0} other texts")
    @CsvSource("0, 2, ''", "8, 9, Paid")
    fun `a copy outside the boxes is read alone within the cap once its bubble has no English`(
        others: Int,
        asked: Int,
        lines: String,
    ) = runTest {
        val texts = List(others) { i ->
            """{"box": [${100 * i}, 900, ${100 * i + 90}, 990], "text": "${"かきくけこさしす"[i].toString().repeat(5)}", """ +
                """"translation": "Other"}"""
        } + """{"box": [600, 600, 640, 640], "text": "$SAME", "translation": "Paid"}"""
        val engine = Numbered(
            """{"boxes": [{"n": 1, "kind": "speech", "text": "$SAME", "translation": ""}], """ +
                """"outside": [${texts.joinToString()}]}""",
        )
        val block = Box(100, 100, 200, 300)

        val read = read(engine, PageMode.RAW, blocks = listOf(lettered(block, bubble = block)))

        (read.joinToString("") { it.lettering } to engine.readAgain) shouldBe (lines to asked)
    }

    // As a title in Latin letters is no text of the page's own language anywhere else
    @ParameterizedTest(name = "beside {0} other texts")
    @ValueSource(ints = [0, 8])
    fun `a copy in no script of the page's is neither asked about nor lettered`(others: Int) = runTest {
        val said = """"kind": "caption", "text": "GAME OVER", "translation": "FIN DEL JUEGO""""
        val texts = List(others) { i ->
            val text = "かきくけこさしす"[i].toString().repeat(5)
            """{"box": [${100 * i}, 900, ${100 * i + 90}, 990], "text": "$text", "translation": "Other"}"""
        } + """{"box": [600, 600, 800, 700], $said}"""
        val engine = Numbered("""{"boxes": [{"n": 1, $said}], "outside": [${texts.joinToString()}]}""")

        val read = read(engine, PageMode.RAW, blocks = listOf(lettered(Box(100, 100, 200, 300))))

        (read.map { it.lettering } to engine.readAgain) shouldBe (emptyList<String>() to others)
    }

    // Said nowhere else, it was paid for all the same
    @Test
    fun `a copy stays where the bubble it copies reads as another line`() = runTest {
        val (short, line) = Box(600, 900, 620, 920) to Box(100, 100, 200, 300)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "kind": "speech", "text": "$SAME", "translation": ""}, """ +
                """{"n": 2, "kind": "speech", "text": "$SAME", "translation": "Paid"}]}""",
            """{"text": "かきくけこ", "translation": "Another"}""",
        )
        val blocks = listOf(lettered(line, bubble = line), TextBlock(short, listOf(short)))

        read(engine, PageMode.RAW, blocks = blocks).map { it.lettering } shouldBe listOf("Another", "Paid")
        engine.readAgain shouldBe 1
    }

    // A block answered blank reads as part of the first line, which then reads as nothing alone; the last holds the
    // same line and nothing answered it
    @Test
    fun `a line whose own read finds none keeps its English beside a copy with none`() = runTest {
        val boxes = listOf(Box(100, 100, 200, 300), Box(300, 600, 400, 800), Box(500, 1100, 600, 1300))
        val engine = Numbered(
            """{"boxes": [{"n": 1, "kind": "speech", "text": "あやゆよわらりる", "translation": "Paid"}, """ +
                """{"n": 2, "kind": "speech", "text": "", "translation": ""}, """ +
                """{"n": 3, "kind": "speech", "text": "あやゆよわらりる", "translation": ""}]}""",
            NOTHING,
            "{",
            """{"text": "$SAME", "translation": "Part"}""",
            NOTHING,
            "{",
        )

        val read = read(engine, PageMode.RAW, blocks = boxes.map { lettered(it, bubble = it) })

        read.map { it.lettering } shouldBe listOf("Paid", "Part", "")
    }

    // Each of the join's two blocks read alone every way it can end, against each answer the join itself can have.
    // Unanswered are exactly those that hold text nothing answered: a read alone that found some the join's lacks, or
    // one unread where no answer of the join's stands
    @ParameterizedTest(name = "{0}, {1}, the join {2}")
    @MethodSource("refusedJoins")
    fun `no text found in a refused join is lost, and none is left with nothing to ask again`(
        first: String,
        third: String,
        join: Pair<String, String>,
    ) = runTest {
        val (text, translation) = join
        val page = captionsAround(""""kind": "none"""", text, translation)
        val engine = Numbered(page, alone(first, "One"), alone("イイイイ", "Two"), alone(third, "Three"))

        val read = read(engine, PageMode.RAW, blocks = AROUND)

        val joined = read.filter { it.lettering == translation && translation.isNotEmpty() }
        val ends = listOf(Triple(first, "One", 0), Triple(third, "Three", 2))
        val answered = ends.filter { (own) -> own[0] !in "{!-?" }
        withClue(read) {
            // An answer paid for is lettered, itself or within the join's
            answered.filterNot { (own, lettering) ->
                read.any { it.lettering == lettering } || (joined.isNotEmpty() && own in text)
            } shouldBe emptyList()
            // Not both, where the join's holds that text whole
            answered.filter { (own, lettering) ->
                joined.isNotEmpty() && own in text && read.any { it.lettering == lettering }
            } shouldBe emptyList()
            // A block with no answer is the join's, or asked again
            read.filter { MissedText.unanswered(it, "es") }.map { it.box } shouldBe ends.filter { (own) ->
                own[0] in "{!?" && (joined.isEmpty() || (own[0] == '?' && own.drop(1) !in text))
            }.map { (_, _, at) -> AROUND[at].box.onPage(720, 1500) }
            // The join's own is lettered once where a block has none and it holds text no block read
            val more = answered.fold(text) { left, (own) -> left.replaceFirst(own, "") }.isNotEmpty() &&
                // The first block's own read, a character apart, is the answer the page read gave it
                !(first == "アアアア" && text == "アアアイ")
            joined.size shouldBe if (translation.isNotEmpty() && answered.size < 2 && more) 1 else 0
        }
    }

    // { garbled, ! refused, - no text, ? left untranslated, = handed back as it was
    private fun alone(own: String, lettering: String) = when (own[0]) {
        '{', '!' -> own
        '=' -> """{"text": "${own.drop(1)}", "translation": "${own.drop(1)}"}"""
        '-' -> """{"text": "", "translation": ""}"""
        '?' -> """{"text": "${own.drop(1)}", "translation": ""}"""
        else -> """{"text": "$own", "translation": "$lettering"}"""
    }

    // A block of its own the page read answered with no text: read alone and garbled, it is asked again on Retry
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        speech with no text written, garbled  | "kind": "speech", "text": "", "translation": "" | {  | 1
        speech with no text written, none     | "kind": "speech", "text": "", "translation": "" | -  | 0
        a bubble answered as no text, garbled | "kind": "none"                                  | {  | 0""",
    )
    fun `a block found to hold text that nothing could read is left unanswered`(
        case: String,
        answer: String,
        reply: String,
        unanswered: Int,
    ) = runTest {
        val box = Box(100, 100, 150, 300)
        val engine = Numbered("""{"boxes": [{"n": 1, $answer}]}""", alone(reply, ""))

        val read = read(engine, PageMode.RAW, blocks = listOf(TextBlock(box, listOf(box), bubble = box)))

        read.count { MissedText.unanswered(it, "es") } shouldBe unanswered
        read.size shouldBe unanswered
    }

    // Each verdict the page read can give a block on its own, against each end of that block read alone: how many are
    // left unanswered, and how many requests go out where the page is read again. A refusal is no reply to keep, so it
    // is asked again then, though alone it leaves no page to read again. A stroke on the art is asked about twice
    @ParameterizedTest(name = "{0}, read alone as {1}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        none in a bubble       | {        | 0 | 0
        none in a bubble       | !DECLINED | 0 | 1
        none in a bubble       | -        | 0 | 0
        none in a bubble       | ?一      | 0 | 0
        none in a bubble       | =ア      | 0 | 0
        none in a bubble       | ?ウウウウ | 1 | 1
        none in a bubble       | =ウウウウ | 1 | 1
        left out in a bubble   | {        | 1 | 1
        left out in a bubble   | !DECLINED | 1 | 1
        left out in a bubble   | -        | 0 | 0
        left out in a bubble   | ?一      | 0 | 0
        left out in a bubble   | =ア      | 0 | 0
        left out in a bubble   | ?ウウウウ | 1 | 1
        left out, another's    | {        | 1 | 1
        left out, another's    | !DECLINED | 1 | 1
        left out, another's    | -        | 0 | 0
        left out, another's    | ?一      | 0 | 0
        left out, another's    | ?ウウウウ | 1 | 1
        speech, nothing written | {        | 1 | 1
        speech, nothing written | !DECLINED | 1 | 1
        speech, nothing written | -        | 0 | 0
        speech, nothing written | =ア      | 0 | 0
        speech, nothing written | ?ウウウウ | 1 | 1
        a stroke on the art    | {        | 0 | 1
        a stroke on the art    | !DECLINED | 0 | 2
        a stroke on the art    | ?一      | 0 | 0
        a stroke on the art    | =一      | 0 | 0
        a line left untranslated | {        | 1 | 1
        a line left untranslated | ?ダメダメ | 1 | 1""",
    )
    fun `a block holds a page back only where it holds text, and noise is not asked about twice`(
        verdict: String,
        reply: String,
        unanswered: Int,
        askedAgain: Int,
    ) = runTest {
        val answer = when (verdict) {
            "none in a bubble" -> """, {"n": 2, "kind": "none"}"""
            "speech, nothing written" -> """, {"n": 2, "kind": "speech", "text": "", "translation": ""}"""
            "a stroke on the art" -> """, {"n": 2, "kind": "sfx", "text": "一", "translation": ""}"""
            "a line left untranslated" -> """, {"n": 2, "kind": "speech", "text": "ダメダメ", "translation": ""}"""
            else -> ""
        }
        val with = if (verdict == "left out, another's") "[2]" else "[]"
        val first = """{"n": 1, "with": $with, "kind": "speech", "text": "アアアア", "translation": "Hola"}"""
        val page = """{"boxes": [$first$answer]}"""
        val box = Box(100, 1200, 150, 1400)
        val onArt = verdict == "a stroke on the art" || with == "[2]"
        val block = TextBlock(box, listOf(box), bubble = box.takeUnless { onArt })
        val storage = TranslationStorage(MemoryTranslationCache(), mockk(relaxed = true), NoPendingCarries)
        val engine = Numbered(page, *Array(4) { alone(reply, "Oye") })
        suspend fun run() = read(kept(engine, storage), PageMode.RAW, blocks = listOf(AROUND[0], block))

        val once = run()
        val before = engine.readAgain
        val again = run()

        withClue(once) {
            once.count { MissedText.unanswered(it, "es") } shouldBe unanswered
            once.size shouldBe 1 + unanswered
            again shouldBe once
            engine.readAgain - before shouldBe askedAgain
        }
    }

    // A join across two bubbles, its partner answered as no text: only what the partner itself reads as counts
    @ParameterizedTest(name = "{0} and {1}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        アアアア | {        | One          | 0
        アアアア | !DECLINED | One          | 0
        アアアア | ?ウウウウ | One          | 1
        {        | {        | Hola         | 0
        {        | ?ウウウウ | Hola         | 1""",
    )
    fun `a refused join's partner answered as no text holds the page back only by text of its own`(
        first: String,
        partner: String,
        lettered: String,
        unanswered: Int,
    ) = runTest {
        val boxes = listOf(Box(100, 100, 150, 300), Box(200, 100, 250, 300))
        val page = """{"boxes": [{"n": 1, "with": [2], "kind": "speech", "text": "アアアア", "translation": "Hola"}, """ +
            """{"n": 2, "kind": "none"}]}"""

        val read = read(
            Numbered(page, alone(first, "One"), alone(partner, "Two")),
            PageMode.RAW,
            blocks = boxes.map { TextBlock(it, listOf(it), bubble = it) },
        )

        read.map { it.lettering }.filter(String::isNotEmpty) shouldBe listOf(lettered)
        read.count { MissedText.unanswered(it, "es") } shouldBe unanswered
    }

    @Test
    fun `a block left unanswered keeps the kind the page read gave it`() = runTest {
        val page = """{"boxes": [{"n": 1, "kind": "sfx", "text": "", "translation": ""}]}"""

        val read = read(Numbered(page, "{"), PageMode.RAW, blocks = AROUND.take(1))

        read.map { it.kind to MissedText.unanswered(it, "es") } shouldBe listOf(RegionKind.SFX to true)
    }

    // Each question would wait out the network again, and may be billed; what an earlier run was answered is still taken
    @Test
    fun `nothing more is asked of a page once a question is cut off, and a kept answer still serves`() = runTest {
        val blank = """"kind": "speech", "text": "", "translation": """""
        val page = """{"boxes": [${(1..4).joinToString { """{"n": $it, $blank}""" }}]}"""
        val boxes = List(4) { Box(100, 100 + 300 * it, 150, 300 + 300 * it) }
        val blocks = boxes.map { TextBlock(it, listOf(it), bubble = it) }
        val storage = TranslationStorage(MemoryTranslationCache(), mockk(relaxed = true), NoPendingCarries)
        suspend fun run(vararg replies: String) = Numbered(page, *replies).let { engine ->
            read(kept(engine, storage), PageMode.RAW, blocks = blocks).map {
                it.lettering
            }.filter(String::isNotEmpty) to
                engine.readAgain
        }

        run("{", alone("アアアア", "Two"), "!NETWORK_ERROR") shouldBe (listOf("Two") to 3)
        run("!NETWORK_ERROR") shouldBe (listOf("Two") to 1)
        run(alone("イイイイ", "One"), alone("ウウウウ", "Three"), alone("エエエエ", "Four")) shouldBe
            (listOf("One", "Two", "Three", "Four") to 3)
    }

    // [engine] behind the gate and the cache a run asks it through, its answers kept in [storage]
    private fun kept(engine: ReadsImages, storage: TranslationStorage) = GatedImages(
        engine,
        SpendGate({ true }) { true },
        ImageAnswers(storage.session(), IMAGE_CHAPTER, "es", Long.MAX_VALUE, "reader", null, PaidRequests(), { true }) {
            true
        },
    )

    @Test
    fun `a refused join's own answer stands on the block that gave it`() = runTest {
        val page = """{"boxes": [{"n": 1, "with": [3], "kind": "caption", "text": "", "translation": ""}, """ +
            """{"n": 2, "kind": "none"}, """ +
            """{"n": 3, "with": [1], "kind": "caption", "text": "アウ", "translation": "Hola adios"}]}"""

        val read = read(Numbered(page, "{", "{", "{"), PageMode.RAW, blocks = AROUND)

        read.map { it.lettering to it.box } shouldBe listOf("Hola adios" to AROUND[2].box.onPage(720, 1500))
    }

    // Saved readings of one line: a refused join's first block answered for it and its partner as no text, then each
    // read alone, the partner garbled. The first block's own read, translated or not, is never a second line
    @ParameterizedTest(name = "{1} read alone as {2}")
    @CsvSource(
        "ja, 忘れてる…, 忘れてる……",
        "ja, 模範解答だな…, 模範解答 だな……",
        "ko, 중요하가, 중요한가",
        "zh, 懇請, 籲請",
    )
    fun `a block's own read a mark or a character apart from its page answer is that answer`(
        from: String,
        page: String,
        own: String,
    ) = runTest {
        suspend fun lettered(reply: String) = read(
            Numbered(
                captionsAround(""""kind": "none"""", page, "Hola"),
                alone(reply, "One"),
                alone("イイイイ", "Two"),
                "{",
            ),
            PageMode.RAW,
            from = from,
            blocks = AROUND,
        ).filter { it.lettering.isNotEmpty() || it.original.isNotEmpty() }.map { it.lettering to it.box }

        val (first, between) = AROUND.map { it.box.onPage(720, 1500) }
        lettered(own) shouldBe listOf("One" to first, "Two" to between)
        lettered("?$own") shouldBe listOf("Hola" to first, "Two" to between)
    }

    // The first block's read a near copy of the join's, then the bubble between them read as all of it
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        a near copy of a block's                   | アアアアイ | アアアアウ/イイイイ/{   | Two,One
        another block's part in other marks        | アアアア…ウウウウ | {/イイイイ/ウウウウ。 | Two,Hola
        a block's in full-width marks              | アアアア！ | アアアア!/イイイイ/{   | Two,One
        a block's near copy and more                | アアアアイウウウウ | アアアアエ/イイイイ/{ | One,Two,Hola
        a line one character apart and more, ja     | 第101号室ですはい | {/イイイイ/第102号室です | Two,Three,Hola
        a line one character apart and more, zh     | 我可以相信你好的 | {/イイイイ/我不可以相信你 | Two,Three,Hola
        a line one character apart and more, ko     | 나는 할 수 있다 정말 | {/イイイイ/나는 할 수 없다 | Two,Three,Hola
        another block's line one character apart    | 나는 할 수 있다 | {/나는 할 수 없다/{ | Two,Hola
        lettered already by another block           | アアアアイ | {/アアアアイ/{          | Two
        a short line it only holds, ja               | まえに言ったでしょ | {/イイイイ/え？    | Two,Three,Hola
        a short line it only holds, unmarked         | まえに言ったでしょ | {/イイイイ/え      | Two,Three,Hola
        a short line it only holds, ko               | 네가 했잖아 | {/イイイイ/네?          | Two,Three,Hola
        a short line it only holds, ending it        | わかりました、はい | {/イイイイ/はい。   | Two,Three,Hola
        a short line it only holds, zh               | 嗯我知道了 | {/イイイイ/嗯？          | Two,Three,Hola
        a block's own short line in other marks      | え？ | え/イイイイ/{                | Two,One
        a long part of it in other marks             | まえに言ったでしょう、ほら | {/イイイイ/まえに言ったでしょう！ | Two,Hola""",
    )
    fun `a refused join's own answer is lettered once`(case: String, text: String, alone: String, lettered: String) =
        runTest {
            val names = listOf("One", "Two", "Three", "Four")
            val replies = alone.split('/').mapIndexed { i, own -> alone(own, names[i]) }
            val page = captionsAround(""""kind": "none"""", text, "Hola")

            val read = read(Numbered(page, *replies.toTypedArray()), PageMode.RAW, blocks = AROUND)

            read.map { it.lettering }.filter(String::isNotEmpty).sorted() shouldBe lettered.split(',').sorted()
        }

    // The page read gave the short block a line of its own, whose characters the longer line also holds
    @ParameterizedTest(name = "{0}, {1}, read alone as {2}")
    @CsvSource(
        "まえに言ったでしょ, え, え",
        "まえに言ったでしょ, え, {",
        "まえに言ったでしょ, え, ?え",
        "네가 했잖아, 네, 네",
        "네가 했잖아, 네, {",
    )
    fun `a short line the page answered itself stays beside a refused join's answer that holds its characters`(
        long: String,
        short: String,
        own: String,
    ) = runTest {
        val page = """{"boxes": [{"n": 1, "with": [3], "kind": "caption", "text": "$long", "translation": "Hola"}, """ +
            """{"n": 2, "kind": "none"}, """ +
            """{"n": 3, "with": [1], "kind": "caption", "text": "$short", "translation": "Huh?"}]}"""
        val replies = arrayOf("{", alone("イイイイ", "Two"), alone(own, "Huh?"))

        val read = read(Numbered(page, *replies), PageMode.RAW, blocks = AROUND)

        read.map { it.lettering }.sorted() shouldBe listOf("Hola", "Huh?", "Two")
    }

    // The rest of the longer line is in the refused join's answer alone, so it stands in place of the part read. Said
    // twice where the short line is the end of it, which costs less than a line lost
    @ParameterizedTest(name = "{0} read alone as {1}, beside {2} read alone as {3}: {4}")
    @CsvSource(
        "まえに言ったでしょ, まえに, え, {, Hola|Huh?|Two",
        "まえに言ったでしょ, まえに, え, え, Hola|Huh?|Two",
        "네가 했잖아, 네가, 네, {, Hola|Huh?|Two",
        "だから、そうだ, だから, そうだ, {, Hola|Huh?|Two",
        // Read alone as all of it, or as another line, the block speaks for itself
        "まえに言ったでしょ, まえに言ったでしょ, え, {, Huh?|One|Two",
        "まえに言ったでしょ, イロハニ, え, {, Huh?|One|Two",
    )
    fun `a line read alone in part is lettered whole beside a short line the page answered itself`(
        long: String,
        part: String,
        short: String,
        own: String,
        lettered: String,
    ) = runTest {
        val page = """{"boxes": [{"n": 1, "with": [3], "kind": "caption", "text": "$long", "translation": "Hola"}, """ +
            """{"n": 2, "kind": "none"}, """ +
            """{"n": 3, "with": [1], "kind": "caption", "text": "$short", "translation": "Huh?"}]}"""
        val replies = arrayOf(alone(part, "One"), alone("イイイイ", "Two"), alone(own, "Huh?"))

        val read = read(Numbered(page, *replies), PageMode.RAW, blocks = AROUND)

        read.map { it.lettering }.sorted() shouldBe lettered.split('|')
    }

    // The page wrote え there, but its own read found no text
    @Test
    fun `a short line its own read found no text for is not lettered`() = runTest {
        val page = """{"boxes": [{"n": 1, "with": [3], "kind": "caption", "text": "まえに言ったでしょ", """ +
            """"translation": "Hola"}, {"n": 2, "kind": "none"}, """ +
            """{"n": 3, "with": [1], "kind": "caption", "text": "え", "translation": "Huh?"}]}"""

        val replies = arrayOf("{", alone("イイイイ", "Two"), alone("-", ""))

        val read = read(Numbered(page, *replies), PageMode.RAW, blocks = AROUND)

        read.map { it.lettering }.sorted() shouldBe listOf("Hola", "Two")
    }

    // More than a few characters of the longer line are no accident, so the join says them already
    @Test
    fun `a longer line its own read garbled is not lettered beside the join that holds it`() = runTest {
        val page = """{"boxes": [{"n": 1, "with": [3], "kind": "caption", "text": "まえに言ったでしょう", """ +
            """"translation": "Hola"}, {"n": 2, "kind": "none"}, """ +
            """{"n": 3, "with": [1], "kind": "caption", "text": "言ったでしょう", "translation": "Told you"}]}"""

        val replies = arrayOf("{", alone("イイイイ", "Two"), "{")

        val read = read(Numbered(page, *replies), PageMode.RAW, blocks = AROUND)

        read.map { it.lettering }.sorted() shouldBe listOf("Hola", "Two")
    }

    // Its own read holds other text it gave no English for, which the longer line's characters do not answer
    @Test
    fun `a short line its own read left untranslated stays unanswered beside the join that holds it`() = runTest {
        val page = """{"boxes": [{"n": 1, "with": [3], "kind": "caption", "text": "まえに言ったでしょ", """ +
            """"translation": "Hola"}, {"n": 2, "kind": "none"}, """ +
            """{"n": 3, "with": [1], "kind": "caption", "text": "え", "translation": "Huh?"}]}"""

        val replies = arrayOf("{", alone("イイイイ", "Two"), alone("?言ったでしょ", ""))

        val read = read(Numbered(page, *replies), PageMode.RAW, blocks = AROUND)

        read.count { MissedText.unanswered(it, "es") } shouldBe 1
    }

    // The partner's own read garbled, the join's answer stands for both blocks
    @Test
    fun `a short answer read alone in other marks is not lettered beside the join that holds it`() = runTest {
        val page = """{"boxes": [{"n": 1, "with": [3], "kind": "caption", "text": "え？", "translation": "Huh?"}, """ +
            """{"n": 2, "kind": "none"}, {"n": 3, "with": [1], "kind": "caption", "text": "行くよ", "translation": "Go"}]}"""

        val read = read(Numbered(page, alone("え", "One"), alone("イイイイ", "Two"), "{"), PageMode.RAW, blocks = AROUND)

        read.map { it.lettering }.filter(String::isNotEmpty).sorted() shouldBe listOf("Huh? Go", "Two")
    }

    @ParameterizedTest
    @CsvSource("はい。", "はい")
    fun `a short line left untranslated is asked again, though a refused join's answer holds its characters`(
        own: String,
    ) = runTest {
        val page = captionsAround(""""kind": "none"""", "はいはい、わかった", "Hola")

        val read = read(Numbered(page, "{", alone("イイイイ", "Two"), alone("?$own", "")), PageMode.RAW, blocks = AROUND)

        read.filter { it.unread }.map { it.original } shouldBe listOf(own)
    }

    // One reply's two texts are two lines, however alike: read as one, a line saying the opposite is lost unseen
    @ParameterizedTest(name = "{0}: {1} and {2}, the join refused {3}")
    @CsvSource(
        "ja, 第101号室です, 第102号室です, false",
        "zh, 我可以相信你, 我不可以相信你, false",
        "zh, 我不可以相信你, 我可以相信你, false",
        "ko, 나는 할 수 있다, 나는 할 수 없다, false",
        "ja, ビル, ビール, false",
        "ja, 行く？, 行く。, false",
        "ja, 第101号室です, 第102号室です, true",
        "zh, 我可以相信你, 我不可以相信你, true",
        "ko, 나는 할 수 있다, 나는 할 수 없다, true",
    )
    fun `two joined blocks one character apart are both lettered`(
        from: String,
        first: String,
        second: String,
        refused: Boolean,
    ) = runTest {
        val partner = if (refused) 3 else 2
        val between = if (refused) """{"n": 2, "kind": "none"}, """ else ""
        val page = """{"boxes": [""" +
            """{"n": 1, "with": [$partner], "kind": "caption", "text": "$first", "translation": "One"}, """ + between +
            """{"n": $partner, "with": [1], "kind": "caption", "text": "$second", "translation": "Two"}]}"""

        val read = read(
            Numbered(page, "{", "{", "{"),
            PageMode.RAW,
            from = from,
            blocks = if (refused) AROUND else BLOCKS.take(2),
        )

        read.map { it.original to it.lettering } shouldBe listOf(first + second to "One Two")
    }

    // Found by its own read and left untranslated, it is no part of the join's answer, which says otherwise
    @Test
    fun `text read alone one character apart from a refused join's stays asked for`() = runTest {
        val replies = arrayOf("{", """{"text": "", "translation": ""}""", alone("?나는 할 수 없다", ""))

        val read = read(
            Numbered(captionsAround(""""kind": "none"""", "나는 할 수 있다", "Hola"), *replies),
            PageMode.RAW,
            from = "ko",
            blocks = AROUND,
        )

        read.filter { it.lettering.isBlank() }.map { it.original to it.unread } shouldBe
            listOf("나는 할 수 없다" to true)
    }

    // One character the page read wrote out itself: a line where it calls it one, else a stroke of the art
    @ParameterizedTest(name = "{0} as {1}, outside every block {2}: read alone {3}, {4} left to ask")
    @CsvSource(
        "え, speech, false, , 1",
        "네, speech, false, , 1",
        "嗯, speech, false, , 1",
        "え, caption, false, , 1",
        "え, sfx, false, , 0",
        "一, sign, false, , 0",
        "え, speech, true, , 1",
        "네, speech, true, , 1",
        "嗯, speech, true, , 1",
        "嗯, caption, true, , 1",
        "え, sfx, true, , 0",
        "一, sign, true, , 0",
        "え, speech, true, Eh, 0",
        "え, speech, false, Eh, 0",
    )
    fun `a line of one character without a translation is asked for again, a stroke is not`(
        text: String,
        kind: String,
        outside: Boolean,
        alone: String?,
        left: Int,
    ) = runTest {
        val own = """"kind": "$kind", "text": "$text", "translation": """""
        val first = """{"n": 1, "kind": "speech", "text": "ダメダメ", "translation": "Hola"}"""
        val page = if (outside) {
            """{"boxes": [$first], "outside": [{"box": [500, 600, 700, 700], $own}]}"""
        } else {
            """{"boxes": [$first, {"n": 2, $own}]}"""
        }
        val far = Box(400, 900, 450, 1100)
        val blocks = listOf(BLOCKS[0]) + listOf(TextBlock(far, listOf(far))).filter { !outside }
        val reply = """{"text": "$text", "translation": "${alone.orEmpty()}"}"""

        val read = read(Numbered(page, reply, reply), PageMode.RAW, blocks = blocks)

        withClue(read) {
            read.count { MissedText.unanswered(it, "es") } shouldBe left
            read.map { it.lettering }.filter(String::isNotEmpty) shouldBe listOfNotNull("Hola", alone)
        }
    }

    // Left unanswered it would keep the page from being lettered at all, which the network's failure does not
    @Test
    fun `a block's read cut off by the network leaves the page its other text`() = runTest {
        val beside = TextBlock(Box(400, 100, 450, 300), listOf(Box(400, 100, 450, 300)))
        val page = """{"boxes": [{"n": 1, "kind": "caption", "text": "アアアア", "translation": "Hola"}, """ +
            """{"n": 2, "kind": "caption", "text": "", "translation": ""}]}"""

        val read = read(Numbered(page, "!NETWORK_ERROR"), PageMode.RAW, blocks = listOf(AROUND[0], beside))

        read.map { it.lettering } shouldBe listOf("Hola")
    }

    @Test
    fun `a block listed as holding part of another's text, left out and unreadable, is left unanswered`() = runTest {
        val far = Box(100, 1200, 150, 1400)
        val engine = Numbered(
            """{"boxes": [{"n": 1, "with": [2], "kind": "caption", "text": "アアアア", "translation": "Hola"}]}""",
            "{",
            "{",
        )

        val read = read(engine, PageMode.RAW, blocks = listOf(AROUND[0], TextBlock(far, listOf(far))))

        read.filter { MissedText.unanswered(it, "es") }.map { it.box } shouldBe listOf(far.onPage(720, 1500))
    }

    // The page's own answer was paid for, so it is lettered; the page is told it was cut off, so it is never kept as read
    @ParameterizedTest
    @EnumSource(names = ["NETWORK_ERROR", "SERVICE_UNAVAILABLE", "RATE_LIMITED"])
    fun `a refused join's block cut off keeps the join's own answer on a page cut off`(code: ErrorCode) = runTest {
        val engine = Numbered(captionsAround(""""kind": "none""""), "!$code", "{", "{").questions()
        val reader = PageReader(engine, { emptyList() }, { AROUND }, to = "es")

        val read = reader.read(Sheet(), PageMode.RAW, "ja", "Spanish")

        read.map { it.lettering } shouldBe listOf("Hola adios")
        reader.second.cutOff?.code shouldBe code
    }

    private fun captionsAround(second: String, text: String = "アウ", translation: String = "Hola adios") =
        """{"boxes": [{"n": 1, "with": [3], "kind": "caption", "text": "$text", "translation": "$translation"}, """ +
            """{"n": 2, $second}, {"n": 3, "with": [1], "kind": "caption", "text": "", "translation": ""}]}"""

    // A title the detector found a stroke of, boxed whole over the bubble beside it that no answer read
    @Test
    fun `text boxed whole over a bubble read alone keeps the part found`() = runTest {
        val stroke = Box(100, 100, 120, 120)
        val beside = Box(200, 100, 260, 300)
        val engine = object : ReadsImages {
            override val boxes = BoxStyle.XY_1000

            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String = when {
                prompt.startsWith("This manga page has numbered") ->
                    """{"boxes": [{"n": 1, "kind": "caption", "text": "天魔殿大門前広場", "translation": "Hall"}, """ +
                        """{"n": 2, "kind": "none", "text": ""}]}"""
                prompt.startsWith("This crop from a manga page shows the text") -> """{"box": [0, 0, 1000, 1000]}"""
                else -> """{"text": "こんにちは", "translation": "Hello"}"""
            }
        }

        val read = read(
            engine,
            PageMode.RAW,
            blocks = listOf(TextBlock(stroke, listOf(stroke)), TextBlock(beside, listOf(beside), bubble = beside)),
        )

        read.map { it.box } shouldBe listOf(stroke, beside).map { it.onPage(720, 1500) }
    }

    /**
     * Answers the page read with [page], each question to read a drawing whole with the next of [wholes] (the last
     * again once they run out), a close transcription with [close] where given, and any other with [alone].
     */
    private class ByPrompt(
        private val page: String,
        private val alone: String,
        vararg wholes: String,
        private val close: String? = null,
    ) : ReadsImages {
        override val boxes = BoxStyle.XY_1000
        private val wholes = wholes.toList()
        var wholeAsked = 0
        var closeAsked = 0

        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String {
            if (prompt.startsWith("Transcribe")) closeAsked++
            return when {
                prompt.startsWith("This manga page has numbered") -> page
                prompt.startsWith("This crop from a manga page shows lettering drawn") ->
                    wholes[minOf(wholeAsked++, wholes.lastIndex)]
                prompt.startsWith("Transcribe") && close != null -> close
                else -> alone
            }
        }
    }

    // A sign of three big glyphs whose block holds only its top (80,160 to 120,290; read again whole from the crop 0,0 to
    // 380,550), a bubble's speech, and a caption on the art in a thin line at 200,300 to 212,420
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        the whole lettering read and kept     | sign   | {"box": [200, 284, 327, 819], "text": "天魔殿大門", "translation": "Demon Hall Gate"} | Demon Hall Gate, Hello, Square | 1
        a box leaving out part of the region  | sign   | {"box": [200, 400, 327, 819], "text": "天魔殿大門", "translation": "Demon Hall Gate"} | Demon Hall, Hello, Square      | 1
        a box over another region's text      | sign   | {"box": [200, 284, 542, 819], "text": "天魔殿大門", "translation": "Demon Hall Gate"} | Demon Hall, Hello, Square      | 1
        a part of it inside the whole box goes | sign   | {"box": [200, 284, 600, 819], "text": "天魔殿大門前の広場", "translation": "Demon Hall Gate"} | Demon Hall Gate, Hello         | 1
        other text inside the whole box stays | sign   | {"box": [200, 284, 600, 819], "text": "天魔殿大門", "translation": "Demon Hall Gate"} | Demon Hall, Hello, Square      | 1
        a shorter reading                     | sign   | {"box": [200, 284, 327, 819], "text": "天", "translation": "Heaven"}                  | Demon Hall, Hello, Square      | 1
        a reading left untranslated           | sign   | {"box": [200, 284, 327, 819], "text": "天魔殿大門", "translation": ""}                | Demon Hall, Hello, Square      | 1
        lettering not drawn is not asked     | speech | {"box": [200, 284, 327, 819], "text": "天魔殿大門", "translation": "Demon Hall Gate"} | Demon Hall, Hello, Square      | 0
        an unreadable answer | sign | { | Demon Hall, Hello, Square | 1""",
    )
    fun `lettering read as drawn is read again whole, kept where that reading holds it and crosses no other`(
        case: String,
        kind: String,
        whole: String,
        lettered: String,
        asked: Int,
    ) = runTest {
        val blocks = listOf(
            TextBlock(Box(80, 160, 120, 290), listOf(Box(80, 160, 120, 290))),
            TextBlock(
                Box(440, 910, 602, 1150),
                (0 until 6).map { Box(440 + 30 * it, 910, 452 + 30 * it, 1150) },
                bubble = Box(420, 890, 622, 1170),
            ),
            TextBlock(Box(200, 300, 212, 420), listOf(Box(200, 300, 212, 420))),
        )
        val engine = ByPrompt(
            """{"boxes": [{"n": 1, "kind": "$kind", "text": "天魔殿", "translation": "Demon Hall"}, """ +
                """{"n": 2, "kind": "speech", "text": "こんにちは", "translation": "Hello"}, """ +
                """{"n": 3, "kind": "caption", "text": "大門前の広場", "translation": "Square"}]}""",
            """{"text": "天魔殿", "translation": "Demon Hall"}""",
            whole,
        )

        val read = read(engine, PageMode.RAW, blocks = blocks)

        read.joinToString { it.lettering } shouldBe lettered
        engine.wholeAsked shouldBe asked
    }

    // A whole box partly over the caption is refused whatever it reads, and a page in Latin letters is never asked: a
    // whole reading there could not be kept
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        a box over another region's text | ja | 天魔殿 | 1 | 0
        a page in Latin letters          | en | DEMON  | 0 | 0""",
    )
    fun `a whole reading that could not be kept is not paid for`(
        case: String,
        from: String,
        sign: String,
        wholeAsked: Int,
        closeAsked: Int,
    ) = runTest {
        val blocks = listOf(
            TextBlock(Box(80, 160, 120, 290), listOf(Box(80, 160, 120, 290))),
            TextBlock(
                Box(440, 910, 602, 1150),
                (0 until 6).map { Box(440 + 30 * it, 910, 452 + 30 * it, 1150) },
                bubble = Box(420, 890, 622, 1170),
            ),
            TextBlock(Box(200, 300, 212, 420), listOf(Box(200, 300, 212, 420))),
        )
        val engine = ByPrompt(
            """{"boxes": [{"n": 1, "kind": "sign", "text": "$sign", "translation": "Demon Hall"}, """ +
                """{"n": 2, "kind": "speech", "text": "こんにちは", "translation": "Hello"}, """ +
                """{"n": 3, "kind": "caption", "text": "大門前の広場", "translation": "Square"}]}""",
            """{"text": "$sign", "translation": "Demon Hall"}""",
            """{"box": [200, 284, 542, 819], "text": "天魔殿大門", "translation": "Demon Hall Gate"}""",
            close = """{"original": "天魔殿大門", "translation": "Demon Hall Gate"}""",
        )

        val _ = read(engine, PageMode.RAW, from = from, blocks = blocks)

        (engine.wholeAsked to engine.closeAsked) shouldBe (wholeAsked to closeAsked)
    }

    // The wide crop's whole reading misreads the stylised glyphs; read again from a close crop of its box, it is right
    @Test
    fun `a drawing read whole takes the close crop's reading of its box over the wide crop's`() = runTest {
        val blocks = listOf(
            TextBlock(Box(80, 160, 120, 290), listOf(Box(80, 160, 120, 290))),
            TextBlock(
                Box(440, 910, 602, 1150),
                (0 until 6).map { Box(440 + 30 * it, 910, 452 + 30 * it, 1150) },
                bubble = Box(420, 890, 622, 1170),
            ),
        )
        val engine = ByPrompt(
            """{"boxes": [{"n": 1, "kind": "sign", "text": "天魔殿", "translation": "Demon Hall"}, """ +
                """{"n": 2, "kind": "speech", "text": "こんにちは", "translation": "Hello"}]}""",
            """{"text": "天魔殿", "translation": "Demon Hall"}""",
            """{"box": [200, 284, 327, 819], "text": "金煌神殿", "translation": "Golden Shrine"}""",
            close = """{"original": "天魔殿大門", "translation": "Demon Hall Gate"}""",
        )

        val read = read(engine, PageMode.RAW, blocks = blocks)

        read.joinToString { it.lettering } shouldBe "Demon Hall Gate, Hello"
    }

    @Test
    fun `a drawing read whole is told the learned names its whole reading holds`() = runTest {
        val sign = Box(80, 160, 120, 290)
        val columns = (0 until 6).map { Box(440 + 30 * it, 910, 452 + 30 * it, 1150) }
        val blocks = listOf(
            TextBlock(sign, listOf(sign)),
            TextBlock(Box(440, 910, 602, 1150), columns, bubble = Box(420, 890, 622, 1170)),
        )
        val answers = ByPrompt(
            """{"boxes": [{"n": 1, "kind": "sign", "text": "天魔殿", "translation": "Demon Hall"}, """ +
                """{"n": 2, "kind": "speech", "text": "こんにちは", "translation": "Hello"}]}""",
            """{"text": "天魔殿", "translation": "Demon Hall"}""",
            """{"box": [200, 284, 327, 819], "text": "天魔殿大門", "translation": "Demon Gate"}""",
            close = """{"original": "天魔殿大門", "translation": "Demon Hall Gate"}""",
        )
        val prompts = mutableListOf<String>()
        val engine = object : ReadsImages by answers {
            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String {
                prompts += prompt
                return answers.askAboutImage(jpeg, prompt)
            }
        }
        val names = PageNames(listOf("大門", "藤原").map { learned(it, "x") })

        val _ = PageReader(engine.questions(), { emptyList() }, { blocks }, { names }, to = "en")
            .read(Sheet(), PageMode.RAW, "ja", "English")

        prompts.map { prompt -> listOf("大門", "藤原").filter { "$it = x" in prompt } } shouldBe
            listOf(listOf("大門", "藤原")) + List(prompts.size - 2) { emptyList() } + listOf(listOf("大門"))
        prompts.size shouldBeGreaterThan 2
    }

    // Two drawn blocks of one column, top and foot, beside a bubble at the page's glyph: the top's whole reading takes
    // in the foot, which is not asked again
    @Test
    fun `a drawing another's whole reading took in is not read whole again`() = runTest {
        val blocks = listOf(
            TextBlock(Box(80, 160, 120, 290), listOf(Box(80, 160, 120, 290))),
            TextBlock(Box(80, 300, 120, 420), listOf(Box(80, 300, 120, 420))),
            TextBlock(
                Box(440, 910, 602, 1150),
                (0 until 6).map { Box(440 + 30 * it, 910, 452 + 30 * it, 1150) },
                bubble = Box(420, 890, 622, 1170),
            ),
        )
        val engine = ByPrompt(
            """{"boxes": [{"n": 1, "kind": "sign", "text": "天魔殿", "translation": "Demon Hall"}, """ +
                """{"n": 2, "kind": "sign", "text": "大門前", "translation": "Front Gate"}, """ +
                """{"n": 3, "kind": "speech", "text": "こんにちは", "translation": "Hello"}]}""",
            """{"text": "天魔殿", "translation": "Demon Hall"}""",
            """{"box": [200, 284, 327, 819], "text": "天魔殿大門前", "translation": "Demon Hall Gate"}""",
        )

        val read = read(engine, PageMode.RAW, blocks = blocks)

        read.map { it.lettering to it.whole } shouldBe listOf("Demon Hall Gate" to true, "Hello" to false)
        engine.wholeAsked shouldBe 1
    }

    // The first crop's box runs to its foot, so a crop three times wider is asked too; its box crosses the caption
    @Test
    fun `a whole reading from the wider crop that crosses other text leaves the first crop's standing`() = runTest {
        val blocks = listOf(
            TextBlock(Box(80, 160, 120, 290), listOf(Box(80, 160, 120, 290))),
            TextBlock(Box(200, 300, 212, 420), listOf(Box(200, 300, 212, 420))),
        )
        val engine = ByPrompt(
            """{"boxes": [{"n": 1, "kind": "sign", "text": "天魔殿", "translation": "Demon Hall"}, """ +
                """{"n": 2, "kind": "caption", "text": "大門前の広場", "translation": "Square"}]}""",
            """{"text": "天魔殿", "translation": "Demon Hall"}""",
            """{"box": [200, 284, 327, 1000], "text": "天魔殿大門", "translation": "Demon Hall Gate"}""",
            """{"box": [100, 140, 300, 420], "text": "天魔殿大門前", "translation": "Wide"}""",
        )

        val read = read(engine, PageMode.RAW, blocks = blocks)

        read.joinToString { it.lettering } shouldBe "Demon Hall Gate, Square"
        engine.wholeAsked shouldBe 2
    }

    private fun named(box: PageBox) = NAMES.entries.firstOrNull { it.value.onPage(720, 1500) == box }?.key ?: "$box"

    // English keeps the wording its questions were always keyed by; any other target is named
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        English                 | into an English one, never
        English (United States) | into an English one, never
        Spanish                 | into one in Spanish, never
        Japanese                | into one in Japanese, never""",
    )
    fun `sound effects are asked for in the target language, English worded as always`(target: String, asked: String) {
        PageReader.soundEffects(target) shouldBe
            "Translate a sound effect or an exclamation $asked Japanese spelled in " +
            "Latin letters, and give one translation, with no alternatives and no explanation in brackets."
    }

    companion object {
        /** A sign the page read gave no English for, and a bubble it did. */
        private const val DRAWN_PAGE =
            """{"boxes": [{"n": 1, "kind": "sign", "text": "天魔殿", "translation": ""}, """ +
                """{"n": 2, "kind": "speech", "text": "こんにちは", "translation": "Hello"}]}"""

        /** The block beside a region holds its English, and its own box none. */
        private const val SAME_LINE =
            """{"red": {"english": "Huh?", "original": true}, "blue": {"english": ""}}"""

        private const val SAME = "あやゆよわ"
        private const val NOTHING = """{"text": "", "translation": ""}"""
        private val A = Box(100, 100, 200, 300)
        private val B = Box(100, 320, 200, 500)
        private val C = Box(400, 100, 500, 300)
        private val D = Box(100, 600, 200, 800)

        // Speech, all in one detected bubble, so no join between them is refused for crossing two
        private val BLOCKS = listOf(A, B, C, D).map { TextBlock(it, listOf(it), bubble = Box(0, 0, 720, 1500)) }

        @JvmStatic
        fun refusedJoins(): List<Arguments> {
            val ends = listOf("{", "!DECLINED", "-", "?ウウウウ")
            val joins = listOf(
                "アアアアウウウウ" to "Hola adios",
                "アアアア" to "Hola",
                "アアアイ" to "Hola",
                "アウ" to "Hola adios",
                "アアアアウウウウ" to "",
                "" to "",
            )
            return (ends + "アアアア" + "アアアアウウウウ").flatMap { first ->
                (ends + "ウウウウ" + "アアアアウウウウ").flatMap { third ->
                    joins.map { Arguments.of(first, third, it) }
                }
            }
        }

        // Two captions with a bubble's text between them
        private val AROUND = listOf(Box(100, 100, 150, 300), Box(250, 100, 300, 300), Box(400, 100, 450, 300))
            .mapIndexed { i, it -> TextBlock(it, listOf(it), Box(240, 90, 310, 310).takeIf { i == 1 }) }
        private val NAMES = mapOf(
            "A" to A,
            "B" to B,
            "C" to C,
            "D" to D,
            "AB" to Box(100, 100, 200, 500),
            "AD" to Box(100, 100, 200, 800),
        )

        private fun answer(
            n: Int,
            text: String,
            translation: String,
            with: List<Int> = emptyList(),
            kind: String = "speech",
        ) = """{"n": $n, "with": $with, "kind": "$kind", "text": "$text", "translation": "$translation"}"""

        private fun case(name: String, from: String, regions: String, vararg answers: String) =
            Arguments.of(name, from, answers.joinToString(), regions)

        private fun kindCase(name: String, kinds: String, vararg answers: String, twoBubbles: Boolean = false) =
            Arguments.of(name, twoBubbles, answers.joinToString(), kinds)

        @JvmStatic
        fun kindCases() = listOf(
            kindCase("speech", "SPEECH", answer(1, "ア", "Hola", kind = "speech")),
            kindCase("caption", "CAPTION", answer(1, "ア", "Hola", kind = "caption")),
            kindCase("sound effect", "SFX", answer(1, "ア", "Hola", kind = "sfx")),
            kindCase("sign", "SIGN", answer(1, "ア", "Hola", kind = "sign")),
            kindCase("no text, still no region", "SPEECH", answer(1, "ア", "Hola"), answer(2, "", "", kind = "none")),
            kindCase("a word the question never offered", "null", answer(1, "ア", "Hola", kind = "bubble")),
            kindCase(
                "joined, the partner repeating its part under another kind",
                "SPEECH",
                answer(1, "アイ", "Hola hey", with = listOf(2)),
                answer(2, "イ", "hey", kind = "caption"),
            ),
            kindCase(
                "joined, each part its own text under one kind",
                "SPEECH",
                answer(1, "ア", "Hola", with = listOf(2)),
                answer(2, "イ", "hey"),
            ),
            kindCase(
                "joined, each part its own text under another kind",
                "null",
                answer(1, "ア", "Hola", with = listOf(2)),
                answer(2, "イ", "hey", kind = "caption"),
            ),
            kindCase("answered blank, then read alone", "SFX", answer(1, "", "", kind = "sfx")),
            kindCase(
                "a refused join, each block its own answer's",
                "CAPTION, null",
                answer(1, "アイ", "Hola hey", with = listOf(2), kind = "caption"),
                answer(2, "", "", with = listOf(1), kind = "none"),
                twoBubbles = true,
            ),
        )

        @JvmStatic
        fun numberedCases() = listOf(
            case("each block its own region", "ja", "Hola@A, Hey@B", answer(1, "ア", "Hola"), answer(2, "イ", "Hey")),
            case(
                "a block answered as no text",
                "ja",
                "Hola@A",
                answer(1, "ア", "Hola"),
                answer(2, "", "", kind = "none"),
            ),
            case(
                "two blocks joined",
                "ja",
                "Hola hey@AB",
                answer(1, "アイ", "Hola hey", with = listOf(2)),
                answer(2, "", "", with = listOf(1)),
            ),
            case(
                "a partner repeating its part of the first box's text",
                "ja",
                "Hola hey@AB",
                answer(1, "アイ", "Hola hey", with = listOf(2)),
                answer(2, "イ", "hey"),
            ),
            case(
                "a partner's text one kana apart from part of the first's, two lines",
                "ja",
                "Hola hey hey@AB",
                answer(1, "アアアアイイイイウ", "Hola hey", with = listOf(2)),
                answer(2, "イイイイエ", "hey"),
            ),
            case(
                "a join over a block answered as no text",
                "ja",
                "Hola bye@AD",
                answer(1, "アエ", "Hola bye", with = listOf(4)),
                answer(2, "", "", kind = "none"),
                answer(4, "", "", with = listOf(1)),
            ),
            case(
                "a partner answered as no text, beside its block",
                "ja",
                "Hola hey@AB",
                answer(1, "アイ", "Hola hey", with = listOf(2)),
                answer(2, "", "", kind = "none"),
            ),
            case(
                "a partner listed but never answered",
                "ja",
                "Hola hey@AB",
                answer(1, "アイ", "Hola hey", with = listOf(2)),
            ),
            case(
                "a partner answered as no text, far from its block",
                "ja",
                "Hola@A",
                answer(1, "ア", "Hola", with = listOf(4)),
                answer(4, "", "", kind = "none"),
            ),
            case("no original on an original page", "ja", "Hey@B", answer(1, "!!", "!!"), answer(2, "イ", "Hey")),
            case("no original on a Latin page", "fr", "BOOM@A", answer(1, "BOUM", "BOOM")),
            case("a block answered empty", "fr", "BOOM@B", answer(1, "", ""), answer(2, "BOUM", "BOOM")),
            case("a number past the last block", "ja", "Hey@B", answer(9, "ア", "Hola"), answer(2, "イ", "Hey")),
            case("a number answered twice", "ja", "Hey@B", answer(2, "イ", "Hey"), answer(2, "ウ", "Oi")),
        )
    }
}
