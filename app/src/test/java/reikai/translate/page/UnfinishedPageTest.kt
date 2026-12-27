@file:OptIn(EngineTransport::class)

package reikai.translate.page

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.util.lang.Hash
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NameSpellings
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.SpelledName
import reikai.translate.Answered
import reikai.translate.AskedChapters
import reikai.translate.ChapterJobSpec
import reikai.translate.ChapterTranslationResult.Reason
import reikai.translate.ChapterTranslator
import reikai.translate.Consent
import reikai.translate.EchoedAnswers
import reikai.translate.KeptNote
import reikai.translate.KeptPage
import reikai.translate.PageWrite
import reikai.translate.PaidRequests
import reikai.translate.PartRead
import reikai.translate.PartResult
import reikai.translate.Payees
import reikai.translate.QueueEntry
import reikai.translate.QueuePlan
import reikai.translate.QueueState
import reikai.translate.QueueSubject
import reikai.translate.SourceHold
import reikai.translate.SpendGate
import reikai.translate.Stopped
import reikai.translate.Tap
import reikai.translate.TranslatedChapter
import reikai.translate.TranslationCaller
import reikai.translate.TranslationFiles
import reikai.translate.TranslationFolder
import reikai.translate.TranslationQueue
import reikai.translate.TranslationQueueStore
import reikai.translate.TranslationRun
import reikai.translate.TranslationStorage
import reikai.translate.chapterOutcome
import reikai.translate.engine.BoxStyle
import reikai.translate.engine.EngineRole
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.Spending
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.keptBytes
import reikai.translate.page.free.Detection
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.letter.LetterPainter
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import tachiyomi.domain.storage.service.StorageManager
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * A page whose second reading the network cut off, from its run to the page read whole: the run, the reader's questions
 * and what is kept of them are the app's own, over a storage folder on disk, and only the models are stood in for.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UnfinishedPageTest {

    @get:Rule
    val root = TemporaryFolder()

    /** An engine that charges unless told otherwise, answering the page with two doubted bubbles; the second one's re-read may be cut off. */
    private inner class Engine(private val isFree: Boolean = false) : TranslationEngine, ReadsImages {
        override val id = 1L
        override val name get() = picked
        override val requiresApiKey = false
        override val isOffline = false
        override val chargesPerUse get() = charges && !isFree
        override val cacheKey = "engine"
        override val tags = TagHandling.NONE
        override val boxes = BoxStyle.XY_1000

        override val takesPrompt get() = cramped.isNotEmpty() && shortens
        override val batchCount = 1

        // Asked only for a cramped line's shorter English, one line a request
        override suspend fun translate(request: TranslationRequest): TranslationResult {
            asked += request.texts
            return shorten(request.texts.single())
        }

        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String {
            if (prompt.startsWith("This manga page has numbered")) {
                asked += "page"
                val answer = pageAnswers.removeFirstOrNull() ?: pageAnswer
                if (answer.startsWith("!")) throw TranslationFailure("page", ErrorCode.valueOf(answer.drop(1)))
                return answer
            }
            val crop = crops.getOrPut(jpeg.toList()) { "again ${crops.size + 1}" }
            asked += crop
            onAsk()
            if (!online && crop == cutCrop) {
                if (cutAnswer.startsWith("!")) throw TranslationFailure("cut", ErrorCode.valueOf(cutAnswer.drop(1)))
                return cutAnswer
            }
            return cropAnswer
        }
    }

    private var charges = true

    // The engine picked now, and what its page is read under beside it, as the glossary's names
    private var picked = "Engine"
    private var names = ""

    // The lettering font, which a page's key holds and its record's does not
    private var font = ""
    private var spellings = NameSpellings()

    // The shorter English each draw was given
    private val shortened = mutableListOf<String?>()
    private var mode = PageMode.RAW

    // The lines a page's lettering is too cramped for, and how the engine answers one asked shorter
    private var cramped = emptyList<String>()
    private var shortens = true
    private var shorten: (String) -> TranslationResult = { TranslationResult.Success(listOf(it.take(3))) }
    private val asked = mutableListOf<String>()
    private val crops = mutableMapOf<List<Byte>, String>()
    private var online = false
    private var cutCrop = "again 2"

    // What the crop cut off is answered with, a failure after !
    private var cutAnswer = "!NETWORK_ERROR"
    private var cropAnswer = """{"original": "かきくけこ", "text": "かきくけこ", "translation": "Better"}"""

    // The text a reading the check doubts holds
    private var doubted = "あ"
    private val lettered = mutableListOf<List<String>>()
    private var onAsk: suspend () -> Unit = {}
    private var pageAnswer = """{"boxes": [{"n": 1, "kind": "speech", "text": "あいうえお", "translation": "One"}, """ +
        """{"n": 2, "kind": "speech", "text": "あやゆよわ", "translation": "Two"}]}"""

    // The kinds of text lettered
    private var kinds = RegionKind.entries.toSet()

    // What each page is answered with in turn, before [pageAnswer]
    private val pageAnswers = ArrayDeque<String>()

    private val engine = Engine()
    private var textEngine = engine
    private var reader = engine
    private val glossary = FakeGlossaryRepository()
    private val chapter = TranslatedChapter(EntryId.Manga(1), 7, "2", "T", "C", "/c")
    private val cache = MemoryTranslationCache()
    private var refuses = emptySet<Refused>()
    private var unreadable = false
    private var unreadableRecords = false

    private enum class Refused { RECORD, PAGE, UNFINISHED }

    // As the app starts: nothing in memory but what the database and the folder hold
    private fun started(): TranslationStorage {
        val folder = TranslationFolder(
            mockk(relaxed = true),
            mockk<StorageManager> {
                every { getTranslationsDirectory() } returns UniFile.fromFile(root.root)
                every { changes } returns MutableSharedFlow()
            },
        )
        val files = object : TranslationFiles by folder {
            override suspend fun writeUnfinishedPage(
                chapter: TranslatedChapter,
                to: String,
                index: Int,
                key: String,
                bytes: ByteArray,
                isCurrent: () -> Boolean,
            ) = if (Refused.UNFINISHED in refuses) {
                PageWrite.NOT_STORED
            } else {
                folder.writeUnfinishedPage(chapter, to, index, key, bytes, isCurrent)
            }

            override suspend fun readPage(chapter: TranslatedChapter, to: String, index: Int, key: String) =
                if (unreadable) KeptPage.Unknown else folder.readPage(chapter, to, index, key)

            override suspend fun readRecord(chapter: TranslatedChapter, to: String, index: Int, key: String) =
                if (unreadableRecords) KeptPage.Unknown else folder.readRecord(chapter, to, index, key)

            override suspend fun writePage(
                chapter: TranslatedChapter,
                to: String,
                index: Int,
                key: String,
                bytes: ByteArray,
                isCurrent: () -> Boolean,
            ) = if (Refused.PAGE in refuses) {
                PageWrite.NOT_STORED
            } else {
                folder.writePage(chapter, to, index, key, bytes, isCurrent)
            }

            override suspend fun writeRecord(
                chapter: TranslatedChapter,
                to: String,
                index: Int,
                key: String,
                bytes: ByteArray,
                isCurrent: () -> Boolean,
            ) = if (Refused.RECORD in refuses) {
                PageWrite.NOT_STORED
            } else {
                folder.writeRecord(chapter, to, index, key, bytes, isCurrent)
            }
        }
        return TranslationStorage(cache, files, NoPendingCarries)
    }

    private lateinit var storage: TranslationStorage

    private val shown = mutableListOf<List<Byte>>()
    private val shownUnfinished = mutableListOf<List<Byte>>()
    private val failures = mutableListOf<ErrorCode?>()

    private val image by lazy { imageOf(0) }

    // Page [index]'s, no two alike
    private fun imageOf(index: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        bitmap.setPixel(index, 0, Color.BLACK)
        // A stroke in each bubble, apart in shade, so each crop is its own image
        bitmap.setPixel(75, 200, Color.BLACK)
        bitmap.setPixel(315, 400, Color.RED)
        for (y in 340 until 420) for (x in 305 until 325) bitmap.setPixel(x, y, Color.GRAY)
        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
    }
    private var part = MangaPart(0, "page", "k", "r", WIDTH, HEIGHT) { image }

    @Before
    fun setUp() {
        storage = started()
        virtualDispatchers()
        mockkObject(ReadingCheck.Companion)
        every { ReadingCheck.opened(any(), any()) } returns mockk {
            every { vote(any(), any(), any(), any(), any()) } returns
                Vote({ if (doubted in it) 1 else 0 })
        }
        mockkObject(LetterPainter.Companion)
        every { LetterPainter.bundled(any()) } returns LetterPainter(Typeface.DEFAULT)
        every { LetterPainter.bundledDrawn(any()) } returns LetterPainter(Typeface.DEFAULT)
        mockkConstructor(PagePipeline::class)
        coEvery {
            anyConstructed<PagePipeline>().read(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            arg<PhoneLock.Due>(5).done()
            List(arg<Int>(2)) { i ->
                runCatching {
                    val raster = arg<suspend (Int) -> Raster>(4)(i)
                    val checking = arg<DetectedReading>(0).read(raster, FOUND)
                    checking.vote(raster) { ReadingCheck.opened(mockk(), mockk()) }
                    checking.checked(raster)
                }.onFailure { if (it is Stopped) throw it }
            }
        }
        // Each English lettered gives a page of its own shade, so two drawings of the page are told apart
        coEvery { anyConstructed<PagePipeline>().draw(any(), any(), any(), any()) } coAnswers {
            val drawings = arg<List<PagePipeline.Drawing>>(1).map { it to it.worded { line -> line in cramped } }
            val shorter = arg<(suspend (List<String>, Boolean) -> List<String?>)?>(3)
            val short = listOf(false, true).associateWith { keptOnly ->
                val asking = drawings.filter { (drawing) -> drawing.shortens && drawing.keptOnly == keptOnly }
                val lines = asking.flatMap { it.second.cramped }.distinct()
                val came = if (lines.isEmpty() || shorter == null) emptyList() else shorter(lines, keptOnly)
                shortened += came
                lines.zip(came).mapNotNull { (line, its) -> its?.let { line to it } }.toMap()
            }
            drawings.map { (drawing, worded) ->
                val answers = short.getValue(drawing.keptOnly).takeIf { drawing.shortens }.orEmpty()
                val english = worded.lines(answers).map { it.text }
                lettered += english
                val drawn = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
                val words = english.joinToString().hashCode() and 0xFF
                drawn.eraseColor(Color.rgb(80 * english.count { it == "Better" }, words, 0))
                val asked = worded.cramped.takeIf { drawing.shortens }.orEmpty().associateWith(answers::get)
                Result.success(PagePipeline.Lettered(drawn, asked))
            }
        }
    }

    @After
    fun tearDown() {
        // A mock holds on to every page it was handed, which adds up over the suite's process
        clearAllMocks()
        unmockkAll()
        resetVirtualDispatchers()
    }

    private fun translator(paid: PaidRequests) = MangaPageTranslator(
        mockk(relaxed = true),
        mockk(),
        mockk(),
        mockk(),
        mockk { every { fileOf(any()) } returns File("unused") },
        mockk(),
        storage,
        glossary,
        paid,
    )

    private suspend fun planned(chapter: TranslatedChapter = this.chapter) = MangaPageTranslator.Plan.Run(
        chapter,
        "ja",
        "en",
        picked,
        "",
        "decision",
        ChapterJobSpec(chapter, emptyList(), textEngine, picked.lowercase(), "ja", "en").stamped(storage.planStamp()),
        reader = reader,
        readKey = picked.lowercase() + names,
        checks = true,
        learnNames = true,
        mode = mode,
        kinds = kinds,
        spellings = spellings,
    )

    private fun TestScope.runs(paid: PaidRequests) = TranslationRun(
        this,
        ChapterTranslator(this, storage, FakeGlossaryRepository(), EchoedAnswers { null }, paid),
        storage,
        mockk { coEvery { translate(any(), any(), any(), any()) } returns null },
    )

    // [joined] takes what a reader that opens the chapter while its page is being read is shown
    private suspend fun TestScope.run(
        mayPay: Boolean = true,
        joined: MutableList<List<Byte>>? = null,
        tap: Tap = Tap(),
        wanted: () -> Boolean = { true },
        asked: AskedChapters? = null,
        // As the reader joins: once this crop is out, under a tap made then where it retries, after this
        joinsAt: String = "again 1",
        retries: Boolean = false,
        joining: () -> Unit = {},
    ): PartResult {
        listOf(this@UnfinishedPageTest.asked, shown, shownUnfinished, failures, lettered, shortened).forEach {
            it.clear()
        }
        val plan = planned()
        val paid = PaidRequests()
        val translator = translator(paid)
        val runs = runs(paid)
        // Its keys as the engine and names picked now make them
        val keyed = if (picked + names == "Engine") "" else picked + names
        val page = MangaPart(0, "page", "k$keyed$font", "r$keyed", WIDTH, HEIGHT) { image }
        val noted = checkNotNull(PageNotes.of(plan, runs)).on(page)
        fun subject(whole: MutableList<List<Byte>>, before: MutableList<List<Byte>>) = translator.subject(
            plan,
            flowOf(noted),
            1,
            SourceHold {},
            shown = { _, bytes -> whole += bytes.toList() },
            failed = { if (whole === shown) failures += it },
            shownBefore = { _, bytes -> before += bytes.toList() },
        )
        val consent = when {
            asked != null -> asked.consent(chapter.chapterId, payees)
            mayPay -> Consent.Agreed(tap) { payees }
            else -> Consent.KeptOnly
        }
        val caller = TranslationCaller(consent, wanted = wanted)
        if (joined != null) {
            onAsk = {
                if (this@UnfinishedPageTest.asked.last() == joinsAt) {
                    onAsk = {}
                    joining()
                    val second =
                        if (retries) TranslationCaller(Consent.Agreed(Tap()) { payees }, wanted = wanted) else caller
                    launch { val _ = runs.run(subject(joined, joined), second) }
                    // Virtual time moves on only once the second run waits on the first one's page
                    delay(1)
                }
            }
        }
        val result = runs.run(subject(shown, shownUnfinished), caller).parts.values.single()
        testScheduler.advanceUntilIdle()
        return result
    }

    private suspend fun isFinished() = storage.finished(listOf(chapter), "en")!!.isNotEmpty()

    private suspend fun held() = storage.session().previousPage(chapter, "en", 0, "k", null).keptBytes()?.toList()

    // A model hands whole balloons back as names, and one learned would be told to every later page
    @Test
    fun `a page teaches the glossary its names and not its balloons`() = runTest {
        pageAnswer = pageAnswer.dropLast(1) + """, "names": [""" +
            """{"source": "いうえ", "target": "Iue", "kind": "character"}, """ +
            """{"source": "あやゆよわ", "target": "Two", "kind": "phrase"}]}"""

        val _ = run()

        glossary.terms(StoredType.MANGA, 1).map { it.source } shouldBe listOf("いうえ")
    }

    // What the page was paid for is on screen from its first run on: through a restart, for a chapter nobody agreed to pay
    // for again, and until the one question cut off is answered
    @Test
    fun `a page cut off is shown from its first reading until Retry, asking only what was cut off, reads it whole`() =
        runTest {
            val first = run()
            val unfinished = shownUnfinished.toList()
            assertSoftly {
                first shouldBe PartResult.Failed(ErrorCode.NETWORK_ERROR)
                failures shouldBe listOf(ErrorCode.NETWORK_ERROR)
                asked shouldBe listOf("page", "again 1", "again 2")
                (unfinished.size to shown.size) shouldBe (1 to 0)
                isFinished() shouldBe false
            }

            storage = started()
            val reopened = run(mayPay = false)
            assertSoftly {
                (reopened as PartResult.Partial).reason shouldBe Reason.NOT_ASKED
                asked shouldBe emptyList()
                shownUnfinished shouldBe unfinished
                held() shouldBe unfinished.single()
            }

            online = true
            val retried = run()
            assertSoftly {
                (retried is PartResult.Whole) shouldBe true
                asked shouldBe listOf("again 2")
                shown.none { it in unfinished } shouldBe true
                held() shouldBe null
                isFinished() shouldBe true
            }

            storage = started()
            val _ = run()
            (asked.size to shown.size) shouldBe (0 to 1)
        }

    // The second bubble left untranslated, its read alone answered with [answer]: the first is lettered all the same, and
    // Retry asks [retries]. The first one's check goes out after it, unless the page was cut off before
    private suspend fun TestScope.shownShort(answer: String, result: PartResult, retries: List<String>) {
        shownShortPage()
        cutCrop = "again 1"
        cutAnswer = answer

        repeat(2) {
            run() shouldBe result
            assertSoftly {
                lettered shouldBe listOf(listOf("One", ""))
                failures shouldBe listOfNotNull((result as? PartResult.Failed)?.code)
                (shownUnfinished.distinct().size to shown.size) shouldBe (1 to 0)
                held() shouldBe shownUnfinished.last()
                isFinished() shouldBe false
            }
        }
        asked shouldBe retries

        online = true
        (run() is PartResult.Whole) shouldBe true
        asked shouldBe retries
        lettered shouldBe listOf(listOf("One", "Better"))
        isFinished() shouldBe true
    }

    // As the queue resumed or the chapter reopened runs it, under the tap that paid for the bubble's read
    @Test
    fun `a page with text answered to no use ends the same under its tap, asking nothing`() = runTest {
        val cases = listOf("!DECLINED", "!CUT_OFF", "!BAD_ANSWER", "{", """{"text": "あやゆよわ", "translation": ""}""")

        cases.associateWith { answer ->
            cache.clear()
            storage = started()
            shownShortPage()
            cutCrop = "again 1"
            cutAnswer = answer
            val tap = Tap()
            val first = run(tap = tap)
            val paid = asked.toList()
            val again = run(tap = tap)
            Triple(paid.count { it == "again 1" }, asked.toList(), again == first && again !is PartResult.Whole)
        } shouldBe cases.associateWith { Triple(1, emptyList<String>(), true) }
    }

    // A setting that alters what is asked, and not who is paid, is no tap, though the page's reader alone charges
    @Test
    fun `a chapter left short of an answer asks nothing under changed settings until Retry`() = runTest {
        textEngine = Engine(isFree = true)
        shownShortPage()
        cutCrop = "again 1"
        cutAnswer = "{"
        val tap = Tap()
        run(tap = tap) shouldBe blankLeft

        names = "changed"
        val _ = run(tap = tap)
        val reopened = asked.toList()
        storage = started()
        val _ = run(tap = Tap(onChapter = false))
        val restarted = asked.toList()
        val _ = run()

        (reopened to restarted) shouldBe (emptyList<String>() to emptyList())
        asked.first() shouldBe "page"
    }

    // The bubble's read alone came back to no use, and the page's other question is still out as the reader taps Retry
    @Test
    fun `Retry on a page still being read asks anew what was answered to no use`() = runTest {
        shownShortPage()
        // The first bubble's text is doubted too, so its check goes out after the second one's read
        pageAnswer = pageAnswer.replace("かかかかか", "あいうえお")
        cutCrop = "again 1"
        cutAnswer = "{"
        val joined = mutableListOf<List<Byte>>()

        val _ = run(joined = joined, joinsAt = "again 2", retries = true, joining = { online = true })

        asked shouldBe listOf("page", "again 1", "again 2", "again 1")
        lettered.last() shouldBe listOf("Better", "Better")
        isFinished() shouldBe true
    }

    private fun shownShortPage() {
        pageAnswer = """{"boxes": [{"n": 1, "kind": "speech", "text": "かかかかか", "translation": "One"}, """ +
            """{"n": 2, "kind": "speech", "text": "あやゆよわ", "translation": ""}]}"""
    }

    // Paid for twice by nobody, and said as what it is, so a run that joined it under a later tap asks it anew
    @Test
    fun `a page whose read is garbled fails as an unreadable answer, asked once under its tap`() = runTest {
        pageAnswer = "garbled"
        val tap = Tap()

        run(tap = tap) shouldBe PartResult.Failed(ErrorCode.BAD_ANSWER)
        asked shouldBe listOf("page")
        run(tap = tap) shouldBe PartResult.Failed(ErrorCode.BAD_ANSWER)
        asked shouldBe emptyList()
    }

    @Test
    fun `a page whose read is cut off fails as cut off, asked once under its tap`() = runTest {
        pageAnswer = "!CUT_OFF"
        val tap = Tap()

        run(tap = tap) shouldBe PartResult.Failed(ErrorCode.CUT_OFF, paidCutOff = true)
        asked shouldBe listOf("page")
        run(tap = tap) shouldBe PartResult.Failed(ErrorCode.CUT_OFF, paidCutOff = true)
        asked shouldBe emptyList()
    }

    private val blankLeft = PartResult.Partial(emptyMap(), Reason.INCOMPLETE)

    @Test
    fun `a page with text cut off by the network is shown without it`() = runTest {
        shownShort("!NETWORK_ERROR", PartResult.Failed(ErrorCode.NETWORK_ERROR), listOf("again 1"))
    }

    @Test
    fun `a page with text a limit cut off is shown without it`() = runTest {
        shownShort("!RATE_LIMITED", PartResult.Failed(ErrorCode.RATE_LIMITED), listOf("again 1"))
    }

    @Test
    fun `a page with text the engine declined is shown without it`() = runTest {
        shownShort("!DECLINED", PartResult.Failed(ErrorCode.DECLINED), listOf("again 1"))
    }

    @Test
    fun `a page with text answered garbled is shown without it`() = runTest {
        shownShort("{", blankLeft, listOf("again 1"))
    }

    @Test
    fun `a page with text left untranslated again is shown without it`() = runTest {
        shownShort("""{"text": "あやゆよわ", "translation": ""}""", blankLeft, listOf("again 1"))
    }

    // Neither says there is no text there, so neither is kept as saying so
    @Test
    fun `a page with text answered with a field left out is shown without it`() = runTest {
        shownShort("""{"text": ""}""", blankLeft, listOf("again 1"))
    }

    @Test
    fun `a page with text answered in Latin letters is shown without it`() = runTest {
        shownShort("""{"text": "AYAYU", "translation": ""}""", blankLeft, listOf("again 1"))
    }

    @Test
    fun `a page with text handed back as it was is shown without it`() = runTest {
        shownShort("""{"text": "あやゆよわ", "translation": "あやゆよわ"}""", blankLeft, listOf("again 1"))
    }

    private val empty = """{"text": "", "translation": ""}"""

    // The read alone answered: there is no text. The spot stays as drawn and holds nothing back
    private suspend fun TestScope.foundEmpty() {
        shownShortPage()
        online = true
        val better = cropAnswer
        cropAnswer = empty

        val asks = List(3) {
            (run() is PartResult.Whole) shouldBe true
            asked.toList().also { _ -> if (it == 0) lettered shouldBe listOf(listOf("One", "")) }
        }
        asks shouldBe listOf(listOf("page", "again 1"), emptyList(), emptyList())
        isFinished() shouldBe true
        PageMarks.spotsOn(shown.single().toByteArray()) shouldBe 1

        val _ = storage.renew(listOf(chapter), "en") {}
        cropAnswer = better
        (run() is PartResult.Whole) shouldBe true
        asked shouldBe listOf("page", "again 1")
        // With no spot the picture's bytes are its own alone
        ("reikai.spots" in String(shown.last().toByteArray(), Charsets.ISO_8859_1)) shouldBe false
    }

    @Test
    fun `a page whose one text its own read finds none in is whole, asked about once until Translate again`() =
        runTest { foundEmpty() }

    @Test
    fun `a page whose one text its own read finds none in is whole on a free engine too`() = runTest {
        charges = false
        foundEmpty()
    }

    @Test
    fun `a spot handed back as it was and found empty is left as drawn`() = runTest {
        shownShortPage()
        pageAnswer = pageAnswer.replace("\"translation\": \"\"", "\"translation\": \"あやゆよわ\"")
        online = true
        cropAnswer = empty

        (run() is PartResult.Whole) shouldBe true

        lettered shouldBe listOf(listOf("One", ""))
        PageMarks.spotsOn(shown.single().toByteArray()) shouldBe 1
    }

    // Paid for, and most of it can be read
    @Test
    fun `english still holding original letters stays lettered where its own read finds no text`() = runTest {
        shownShortPage()
        pageAnswer =
            pageAnswer.replace("あやゆよわ", "ゴゴゴゴ").replace("\"translation\": \"\"", "\"translation\": \"Rumble ゴゴ\"")
        online = true
        cropAnswer = empty

        (run() is PartResult.Whole) shouldBe true

        lettered shouldBe listOf(listOf("One", "Rumble ゴゴ"))
        PageMarks.spotsOn(shown.single().toByteArray()) shouldBe 0
    }

    // The user asked for it to be left as drawn, so it is nothing to tell them
    @Test
    fun `an empty spot of a kind left as drawn is not counted`() = runTest {
        kinds -= RegionKind.SFX
        shownShortPage()
        pageAnswer = pageAnswer.replace(""""n": 2, "kind": "speech"""", """"n": 2, "kind": "sfx"""")
        online = true
        cropAnswer = empty

        (run() is PartResult.Whole) shouldBe true

        PageMarks.spotsOn(shown.last().toByteArray()) shouldBe 0
    }

    @Test
    fun `a page with an empty spot and a line nobody could read stays unfinished, asking that line alone`() = runTest {
        shownShortPage()
        pageAnswer = pageAnswer.replace("\"translation\": \"One\"", "\"translation\": \"\"")
        cropAnswer = empty
        cutCrop = "again 1"
        cutAnswer = "{"

        repeat(2) { run() shouldBe blankLeft }

        asked shouldBe listOf("again 1")
        isFinished() shouldBe false
    }

    @Test
    fun `a page an unusable reply left unfinished is whole once a later tap finds its spot empty`() = runTest {
        shownShortPage()
        cropAnswer = empty
        cutCrop = "again 1"
        cutAnswer = "{"
        run() shouldBe blankLeft

        online = true
        (run() is PartResult.Whole) shouldBe true

        asked shouldBe listOf("again 1")
        isFinished() shouldBe true
    }

    @Test
    fun `a page of nothing but empty spots is whole and shows its original`() = runTest {
        shownShortPage()
        pageAnswer = pageAnswer.replace("\"translation\": \"One\"", "\"translation\": \"\"")
        online = true
        cropAnswer = empty

        repeat(2) { (run() is PartResult.Whole) shouldBe true }

        asked shouldBe emptyList()
        val file = shown.single().toByteArray()
        (PageMarks.isAsItWas(file) to PageMarks.spotsOn(file)) shouldBe (true to 2)
        lettered shouldBe emptyList()
        isFinished() shouldBe true
    }

    // It would show its original for good, though the page has text now
    @Test
    fun `a page left as it was before Translate again gives way to a first reading that found text`() = runTest {
        val answers = pageAnswer to cropAnswer
        pageAnswer = """{"boxes": []}"""
        cropAnswer = """{"text": "", "translation": ""}"""
        online = true
        (run() is PartResult.Whole) shouldBe true
        val _ = storage.renew(listOf(chapter), "en") {}
        held() shouldBe emptyList()
        pageAnswer = answers.first
        cropAnswer = answers.second
        crops.clear()
        online = false

        run() shouldBe PartResult.Failed(ErrorCode.NETWORK_ERROR)

        val unfinished = shownUnfinished.single()
        held() shouldBe unfinished
    }

    // Given Translate again, the page is read as [reading] makes it, its second bubble's own read finding no text
    private suspend fun TestScope.readAgainEmpty(reading: () -> Unit = {}) {
        val _ = storage.renew(listOf(chapter), "en") {}
        crops.clear()
        shownShortPage()
        cropAnswer = empty
        reading()
    }

    private val nothingAnswered = { pageAnswer = pageAnswer.replace("\"One\"", "\"\"") }

    // The page ends lettered as [lines], and no later run or start of the app asks about it
    private suspend fun TestScope.endsAs(lines: List<String>) {
        (run() is PartResult.Whole) shouldBe true
        asked.first() shouldBe "page"
        lettered shouldBe listOf(lines)
        PageMarks.spotsOn(shown.single().toByteArray()) shouldBe 0
        val page = shown.toList()
        isFinished() shouldBe true
        repeat(3) {
            if (it == 2) storage = started()
            (run() is PartResult.Whole) shouldBe true
            (asked.toList() to shown.toList()) shouldBe (emptyList<String>() to page)
        }
        held() shouldBe null
    }

    @Test
    fun `an empty spot takes the line the page held there before Translate again`() = runTest {
        for (paid in listOf(true, false)) {
            val answers = pageAnswer to cropAnswer
            charges = paid
            online = true
            (run() is PartResult.Whole) shouldBe true
            val old = lettered.single()
            readAgainEmpty()
            endsAs(listOf("One", old.last()))
            readAgainEmpty(nothingAnswered)
            endsAs(listOf("One", old.last()))
            pageAnswer = answers.first
            cropAnswer = answers.second
            crops.clear()
            val _ = storage.renew(listOf(chapter), "en") {}
        }
    }

    // The old page lettered a pattern as text, beside a line now read better
    @Test
    fun `a corrected line takes the place of the old one on each Translate again`() = runTest {
        online = true
        val _ = run()
        val old = lettered.single().last()
        for (better in listOf("Corrected", "Again", "Once more")) {
            readAgainEmpty { pageAnswer = pageAnswer.replace("\"One\"", "\"$better\"") }
            endsAs(listOf(better, old))
        }
    }

    // Its shorter English was paid for before Translate again, and a line read anew is asked for anew
    @Test
    fun `an old line an empty spot takes is not asked shorter again`() = runTest {
        online = true
        cramped = listOf("One", "Better")
        (run() is PartResult.Whole) shouldBe true
        asked shouldContain "Better"

        readAgainEmpty()
        // Later than the answers above whatever the clock says
        cache.renewed.replaceAll { _, _ -> Long.MAX_VALUE }

        (run() is PartResult.Whole) shouldBe true
        (lettered.first() to asked.filter { it in cramped }) shouldBe (listOf("One", "Bet") to listOf("One"))
        storage = started()
        (run() is PartResult.Whole) shouldBe true
        asked shouldBe emptyList()
    }

    // An invented line leaves so, as does one a changed Find text no longer finds
    @Test
    fun `a page read anew as holding no text takes the place of the one held whole`() = runTest {
        online = true
        val _ = run()
        readAgainEmpty { pageAnswer = """{"boxes": []}""" }

        (run() is PartResult.Whole) shouldBe true
        PageMarks.isAsItWas(shown.single().toByteArray()) shouldBe true
        (run() is PartResult.Whole) shouldBe true
        asked shouldBe emptyList()
        isFinished() shouldBe true
    }

    private fun record() = root.root.walk().single { it.isFile && it.name.startsWith("read.") }

    @Test
    fun `an empty spot stays as drawn where the old record is gone or broken`() = runTest {
        online = true
        for (lose in listOf<(File) -> Unit>({ it.delete() shouldBe true }, { it.writeText("{") })) {
            val answers = pageAnswer to cropAnswer
            val _ = run()
            lose(record())
            readAgainEmpty()
            storage = started()

            (run() is PartResult.Whole) shouldBe true

            lettered shouldBe listOf(listOf("One", ""))
            PageMarks.spotsOn(shown.single().toByteArray()) shouldBe 1
            pageAnswer = answers.first
            cropAnswer = answers.second
            crops.clear()
            val _ = storage.renew(listOf(chapter), "en") {}
        }
    }

    // Kept without it, the page would lose for good a line that was paid for
    @Test
    fun `a page with an empty spot fails while the folder cannot tell what it held there`() = runTest {
        online = true
        val _ = run()
        val (whole, old) = shown.single() to lettered.single().last()
        readAgainEmpty()
        onAsk = { unreadableRecords = true }

        run() shouldBe PartResult.Failed(ErrorCode.STORAGE_FAILED)

        shown shouldBe emptyList()
        held() shouldBe whole
        onAsk = {}
        unreadableRecords = false
        (run() is PartResult.Whole) shouldBe true
        (asked.toList() to lettered.toList()) shouldBe (emptyList<String>() to listOf(listOf("One", old)))
    }

    // Read again on Retry, it would stand beside the old line otherwise, shown as paid for and not kept
    @Test
    fun `a reading still short of an answer takes nothing of the old one`() = runTest {
        online = true
        val _ = run()
        readAgainEmpty(nothingAnswered)
        root.root.walk().filter { it.isFile && it.extension == "webp" }.forEach { it.delete() shouldBe true }
        online = false

        run() shouldBe PartResult.Failed(ErrorCode.NETWORK_ERROR)

        lettered shouldBe emptyList()
    }

    @Test
    fun `an empty spot takes the line of a record kept under the key before`() = runTest {
        online = true
        val _ = run()
        val old = lettered.single().last()
        readAgainEmpty()
        part = MangaPart(0, "page", "k2", "r2", WIDTH, HEIGHT, legacyKey = "k", legacyRecord = "r") { image }

        (run() is PartResult.Whole) shouldBe true
        lettered shouldBe listOf(listOf("One", old))
        val page = shown.toList()

        storage = started()
        part = MangaPart(0, "page", "k2", "r2", WIDTH, HEIGHT) { image }
        (run() is PartResult.Whole) shouldBe true
        (asked.toList() to shown.toList()) shouldBe (emptyList<String>() to page)
        isFinished() shouldBe true
    }

    // Asked for anew, it is what the tap was for
    @Test
    fun `a spot the page held empty too stays as drawn`() = runTest {
        shownShortPage()
        online = true
        cropAnswer = empty
        val _ = run()
        val _ = storage.renew(listOf(chapter), "en") {}
        pageAnswer = pageAnswer.replace("\"One\"", "\"Other\"")

        (run() is PartResult.Whole) shouldBe true

        lettered shouldBe listOf(listOf("Other", ""))
    }

    @Test
    fun `a page of nothing but empty spots gives way to a first reading that found text`() = runTest {
        val answers = pageAnswer
        shownShortPage()
        nothingAnswered()
        cropAnswer = empty
        online = true
        (run() is PartResult.Whole) shouldBe true
        val _ = storage.renew(listOf(chapter), "en") {}
        pageAnswer = answers
        crops.clear()
        online = false

        run() shouldBe PartResult.Failed(ErrorCode.NETWORK_ERROR)

        lettered.size shouldBe 1
        held() shouldBe shownUnfinished.last()
    }

    // A region that is cut off every time still leaves the page lettered, each run asking it alone
    @Test
    fun `a page whose one question is cut off every time stays shown and asks that one alone each run`() = runTest {
        val _ = run()
        val unfinished = shownUnfinished.single()

        val again = run()

        again shouldBe PartResult.Failed(ErrorCode.NETWORK_ERROR)
        asked shouldBe listOf("again 2")
        shownUnfinished.distinct() shouldBe listOf(unfinished)
    }

    // A page read whole was paid for in full, so it stays on screen over a first reading made since Translate again
    @Test
    fun `a page held whole before Translate again stays over the new reading cut off`() = runTest {
        online = true
        val _ = run()
        val whole = shown.single()
        val _ = storage.renew(listOf(chapter), "en") {}
        online = false

        val result = run()

        assertSoftly {
            result shouldBe PartResult.Failed(ErrorCode.NETWORK_ERROR)
            shownUnfinished shouldBe listOf(whole)
            held() shouldBe whole
            root.root.walk().filter { it.isFile && it.extension == "webp" }.count() shouldBe 1
        }
        // Nor does it count as read since, on the next run
        run() shouldBe PartResult.Failed(ErrorCode.NETWORK_ERROR)
    }

    @Test
    fun `a page kept whole is shown after the engine is changed, credited to who drew it and asked for nothing`() =
        runTest {
            online = true
            val _ = run()
            val whole = shown.single()
            picked = "Other"
            storage = started()

            for (mayPay in listOf(true, false)) {
                run(mayPay) shouldBe PartResult.Whole(emptyMap(), "Engine")
                assertSoftly {
                    asked shouldBe emptyList()
                    shown shouldBe listOf(whole)
                    isFinished() shouldBe true
                }
            }
            picked = "Engine"
            val _ = run()
            asked shouldBe emptyList()
        }

    @Test
    fun `a page given Translate again after the change is read anew by the new engine, the old one shown till then`() =
        runTest {
            online = true
            val _ = run()
            val whole = shown.single()
            picked = "Other"
            val _ = storage.renew(listOf(chapter), "en") {}

            run(mayPay = false).let { it is PartResult.Whole } shouldBe false
            (asked to shownUnfinished) shouldBe (emptyList<String>() to listOf(whole))

            run() shouldBe PartResult.Whole(emptyMap(), "Other")
            asked.first() shouldBe "page"

            // The one asked for last stays, whichever engine is picked after
            picked = "Engine"
            run() shouldBe PartResult.Whole(emptyMap(), "Other")
            asked shouldBe emptyList()
        }

    @Test
    fun `a page whose names changed under the same engine is read anew`() = runTest {
        online = true
        val _ = run()
        names = " Leon"

        val _ = run()

        asked.first() shouldBe "page"
    }

    // Its first reading was paid for and shown
    @Test
    fun `an unfinished page stays shown after the engine is changed, and only a tap has it read again`() = runTest {
        val _ = run()
        val paid = shownUnfinished.single()
        picked = "Other"
        storage = started()

        run(mayPay = false).let { it is PartResult.Whole } shouldBe false
        (asked to shownUnfinished) shouldBe (emptyList<String>() to listOf(paid))
        isFinished() shouldBe false

        online = true
        run() shouldBe PartResult.Whole(emptyMap(), "Other")
        asked.first() shouldBe "page"
    }

    // A strip cut into slices often holds the same blank or black one twice; each slice's seams make its page its own
    @Test
    fun `a strip with two slices alike keeps every page after the engine is changed`() = runTest {
        val images = listOf(0, 1, 2, 1, 4).map(::imageOf)
        val slices = images.map { bytes -> Slice(Hash.sha256(bytes), 800 to 4000) { bytes } }
        suspend fun open(decision: String, keep: Boolean): List<Boolean> {
            val plan = planned().copy(decision = decision, readDecision = decision)
            val runs = runs(PaidRequests())
            val notes = checkNotNull(PageNotes.of(plan, runs))
            val parts = slices.indices.map {
                val (above, below) = slices.getOrNull(it - 1) to slices.getOrNull(it + 1)
                notes.on(MangaPageTranslator.partOf(decision, decision, it, slices[it], above, below))
            }
            if (keep) {
                parts.zip(images) { part, image ->
                    val _ = storage.session()
                        .writePage(chapter, "en", part.index, part.key, plan.text.stamp, decision, image)
                }
            }
            val subject = translator(PaidRequests())
                .subject(plan, parts.asFlow(), parts.size, SourceHold {}, { _, _ -> }, {})
            return runs.run(subject, TranslationCaller(Consent.KeptOnly) { true })
                .parts.values.map { it is PartResult.Whole }
        }
        val _ = open("first", keep = true)
        picked = "Other"

        open("second", keep = false) shouldBe List(5) { true }
    }

    // One in the reading language already is cleaned, never the page an earlier engine lettered from another
    @Test
    fun `a page translated before its chapter was taken as in the reading language is read anew`() = runTest {
        online = true
        val _ = run()
        picked = "Other"
        mode = PageMode.OVERLAID

        val _ = run()

        asked.isEmpty() shouldBe false
    }

    // Kept by a version that noted none
    @Test
    fun `a page kept with no note is shown after a change once its chapter was opened`() = runTest {
        storage.session().writePage(chapter, "en", 0, "k", storage.planStamp(), "decision", image) shouldBe
            PageWrite.KEPT
        val _ = run(mayPay = false)
        shown shouldBe listOf(image.toList())
        picked = "Other"

        val _ = run()

        (asked to shown) shouldBe (emptyList<String>() to listOf(image.toList()))
    }

    // The next reading leaves the second bubble blank and is cut off asking about it
    private fun readsPoorer() {
        shownShortPage()
        crops.clear()
        cutCrop = "again 1"
        cutAnswer = "!NETWORK_ERROR"
        online = false
    }

    private suspend fun TestScope.fullerStays() {
        val full = shownUnfinished.single()
        BitmapFactory.decodeByteArray(full.toByteArray(), 0, full.size).width shouldBe WIDTH
        val _ = storage.renew(listOf(chapter), "en") {}
        readsPoorer()

        run() shouldBe PartResult.Failed(ErrorCode.NETWORK_ERROR)
        assertSoftly {
            shownUnfinished shouldBe listOf(full)
            held() shouldBe full
        }
        storage = started()
        val _ = run(mayPay = false)
        shownUnfinished shouldBe listOf(full)
    }

    // Every English it shows was paid for, so none of it goes for a reading with less
    @Test
    fun `an unfinished page stays over a reading since Translate again that answered less of it`() = runTest {
        val _ = run()
        lettered shouldBe listOf(listOf("Better", "Two"))

        fullerStays()

        // As full, it is the one made since
        val before = held()
        crops.clear()
        pageAnswer = """{"boxes": [{"n": 1, "kind": "speech", "text": "あいうえお", "translation": "One"}, """ +
            """{"n": 2, "kind": "speech", "text": "あやゆよわ", "translation": "Two"}]}"""
        val _ = storage.renew(listOf(chapter), "en") {}
        run() shouldBe PartResult.Failed(ErrorCode.NETWORK_ERROR)
        lettered shouldBe listOf(listOf("One", "Two"))
        (held() == before) shouldBe false
        held() shouldBe shownUnfinished.last()
    }

    @Test
    fun `a page read whole whose record was not stored stays over a reading that answered less of it`() = runTest {
        online = true
        refuses = setOf(Refused.RECORD)
        val _ = run()
        refuses = emptySet()

        fullerStays()
    }

    // It does not say how full it is
    @Test
    fun `an unfinished page kept by an older version is shown, and gives way to any reading`() = runTest {
        // Whatever byte it happens to end with
        val old = image + 100
        storage.session().writeUnfinishedPage(chapter, "en", 0, "k", storage.planStamp(), "decision", old) shouldBe
            PageWrite.KEPT
        readsPoorer()

        run() shouldBe PartResult.Failed(ErrorCode.NETWORK_ERROR)

        shownUnfinished.first() shouldBe old.toList()
        shownUnfinished.size shouldBe 2
        held() shouldBe shownUnfinished.last()
    }

    // Scrolled away while the page's question is out, its reader is told nothing, and would pay for it again on return
    private suspend fun TestScope.pageRead(leaves: Boolean, full: Boolean, marks: Boolean) {
        cache.full = full
        val tap = Tap()
        val _ = run(tap = tap, wanted = { !leaves || "page" !in asked })
        asked.first() shouldBe "page"
        tap.unstored shouldBe marks
    }

    @Test
    fun `a tap whose page's answer nothing could keep pays for no other run`() = runTest {
        pageRead(leaves = false, full = true, marks = true)
    }

    @Test
    fun `a tap whose page's answer nothing could keep pays for no other run, its reader gone`() = runTest {
        pageRead(leaves = true, full = true, marks = true)
    }

    @Test
    fun `a tap whose page's answer was kept pays for its chapter's next run`() = runTest {
        pageRead(leaves = true, full = false, marks = false)
    }

    private val payees get() = Payees(Spending.payee(engine))

    private fun tapped() =
        AskedChapters(StoredType.MANGA, MutableStateFlow(emptyMap()), { payees }, storage.taps).apply { ask(7) }

    // Its answers are in the database, so drawing it again on return costs nothing
    @Test
    fun `a page the folder refused is shown again on return under the same tap, asking nothing`() = runTest {
        online = true
        refuses = Refused.entries.toSet()
        val tapped = tapped()
        val _ = run(asked = tapped)
        val paid = shownUnfinished.toList()

        val _ = run(asked = tapped)

        (asked to shownUnfinished) shouldBe (emptyList<String>() to paid)
        paid.size shouldBe 1
    }

    // Deleted while it waits for Retry on what it lacks, a page is paid for anew only by a tap made since
    private suspend fun TestScope.deletedWaiting(asks: List<String>) {
        val tapped = tapped()
        val _ = run(asked = tapped)
        asked shouldBe asks
        val _ = storage.forget(listOf(chapter)) {}

        val left = run(asked = tapped)
        assertSoftly {
            (left as? PartResult.Partial)?.reason shouldBe Reason.NOT_ASKED
            (asked + shown + shownUnfinished) shouldBe emptyList()
        }

        online = true
        shorten = { TranslationResult.Success(listOf(it.take(3))) }
        tapped.ask(7)
        (run(asked = tapped) is PartResult.Whole) shouldBe true
        asked shouldBe asks
        (run(asked = tapped) is PartResult.Whole) shouldBe true
        asked shouldBe emptyList()
    }

    @Test
    fun `a page deleted with a bubble still unread is paid for again only by another tap`() = runTest {
        deletedWaiting(listOf("page", "again 1", "again 2"))
    }

    @Test
    fun `a page deleted with a line left cramped is paid for again only by another tap`() = runTest {
        answersCramped(LONG)
        shorten = failing(ErrorCode.NETWORK_ERROR)
        deletedWaiting(listOf("page", LONG))
    }

    // Two pages alike in two batches, as a strip's band is read again in the next one: one run pays for a question once,
    // whatever came of it, and Retry, a run of its own, asks again
    @Test
    fun `a question left unanswered is paid for once a run, whichever batch asks it`() = runTest {
        shownShortPage()
        cropAnswer = "{"
        val spec = ChapterJobSpec(chapter, emptyList(), engine, "engine", "ja", "en").stamped(storage.planStamp())
        val plan = MangaPageTranslator.Plan.Run(
            chapter, "ja", "en", "Engine", "", "decision", spec, reader = engine, readKey = "engine",
        )
        val translator = translator(PaidRequests())
        val gate = SpendGate({ true }) { true }
        suspend fun runs() {
            val subject = translator.subject(plan, flowOf(part), 2, SourceHold {}, { _, _ -> }, {}) as MangaSubject
            repeat(2) { i ->
                val read = subject.read(
                    listOf(
                        MangaPart(i, "page", "k$i", "r$i", WIDTH, HEIGHT) {
                            image
                        },
                    ),
                    gate,
                ).single()
                (read as PartRead.Ok).read.regions.map { it.lettering } shouldBe listOf("One", "")
            }
        }

        runs()
        asked shouldBe listOf("page", "again 1")
        runs()
        asked shouldBe listOf("page", "again 1", "again 1")
    }

    // The folder full, nothing is kept, but what was paid for is seen while the reader is open; its answers are in the
    // database, so Retry pays for none of them again
    private suspend fun TestScope.shownThoughRefused(refused: Set<Refused>, unanswered: List<String>) {
        online = unanswered.isEmpty()
        refuses = refused
        val result = run()
        assertSoftly {
            result shouldBe PartResult.Failed(ErrorCode.STORAGE_FAILED)
            failures shouldBe listOf(ErrorCode.STORAGE_FAILED)
            (shownUnfinished.size to shown.size) shouldBe (1 to 0)
            held() shouldBe null
            isFinished() shouldBe false
        }

        val _ = run(mayPay = false)
        asked shouldBe emptyList()
        isFinished() shouldBe false

        refuses = emptySet()
        online = true
        (run() is PartResult.Whole) shouldBe true
        asked shouldBe unanswered
        isFinished() shouldBe true
    }

    @Test
    fun `a finished page the folder cannot take is shown, and Retry asks a charging engine nothing`() = runTest {
        shownThoughRefused(setOf(Refused.PAGE), emptyList())
    }

    @Test
    fun `a finished page the folder cannot take is shown, and Retry asks a free engine nothing`() = runTest {
        charges = false
        shownThoughRefused(setOf(Refused.PAGE), emptyList())
    }

    @Test
    fun `a finished page a full folder can take no file of is shown, and Retry asks nothing`() = runTest {
        shownThoughRefused(Refused.entries.toSet(), emptyList())
    }

    @Test
    fun `a first reading the folder cannot take is shown, and Retry asks a charging engine the rest`() = runTest {
        shownThoughRefused(Refused.entries.toSet(), listOf("again 2"))
    }

    @Test
    fun `a first reading the folder cannot take is shown, and Retry asks a free engine the rest`() = runTest {
        charges = false
        shownThoughRefused(Refused.entries.toSet(), listOf("again 2"))
    }

    private suspend fun TestScope.shownToBoth(network: Boolean, refused: Set<Refused>) {
        online = network
        refuses = refused
        val joined = mutableListOf<List<Byte>>()

        val _ = run(joined = joined)

        asked shouldBe listOf("page", "again 1", "again 2")
        joined shouldBe shown + shownUnfinished
        joined.size shouldBe 1
    }

    @Test
    fun `a reader that joins a page being read is shown it cut off`() = runTest {
        shownToBoth(network = false, refused = emptySet())
    }

    @Test
    fun `a reader that joins a page being read is shown it cut off though the folder cannot take it`() = runTest {
        shownToBoth(network = false, refused = Refused.entries.toSet())
    }

    @Test
    fun `a reader that joins a page being read is shown it whole though the folder cannot take it`() = runTest {
        shownToBoth(network = true, refused = Refused.entries.toSet())
    }

    // Read on the phone and translated by a text engine, whose job says what it left
    @Test
    fun `a page the text engine answered in part is lettered with that, recorded only once whole`() = runTest {
        val spec = ChapterJobSpec(chapter, emptyList(), engine, "engine", "ja", "en").stamped(storage.planStamp())
        val plan = MangaPageTranslator.Plan.Run(chapter, "ja", "en", "Engine", "", "decision", spec)
        val regions = listOf("あいう", "かきく").map { PageRegion(PageBox(0f, 0f, 1f, 1f), it, "", letterBox = null) }
        val both = mapOf("あいう" to "One", "かきく" to "Two")
        val one = both - "かきく"
        val full = ErrorCode.STORAGE_FAILED
        val cases = mapOf(
            PartResult.Partial(one, Reason.INCOMPLETE) to Triple(listOf("One", ""), null, false),
            PartResult.Partial(one, Reason.ENGINE_FAILED, ErrorCode.RATE_LIMITED) to
                Triple(listOf("One", ""), ErrorCode.RATE_LIMITED, false),
            PartResult.Partial(one, Reason.ENGINE_FAILED, full) to Triple(listOf("One", ""), full, false),
            PartResult.Partial(both, Reason.ENGINE_FAILED, full) to Triple(listOf("One", "Two"), full, true),
            PartResult.Partial(one, Reason.STOPPED) to Triple(null, null, false),
        )
        cases.entries.forEachIndexed { i, (result, expected) ->
            lettered.clear()
            val page = MangaPart(i, "page", "k$i", "r$i", WIDTH, HEIGHT) { image }
            val subject = translator(PaidRequests())
                .subject(plan, flowOf(page), 1, SourceHold {}, { _, _ -> }, {}) as MangaSubject
            val read = PageRead(regions, BooleanArray(WIDTH * HEIGHT))
            val gate = SpendGate({ true }) { true }

            val applied = subject.apply(listOf(Answered(page, read, result)), gate).single()

            withClue(result) {
                Triple(lettered.singleOrNull(), applied.error, subject.isRecorded(page)) shouldBe expected
                (applied is PartResult.Whole) shouldBe false
            }
        }
    }

    // A page read whole in one reply, its bubbles answered with [lines], each too cramped
    private fun answersCramped(vararg lines: String) {
        pageAnswer = pageAnswer.replace("あ", "か")
        listOf("One", "Two").zip(lines).forEach { (short, line) -> pageAnswer = pageAnswer.replace(short, line) }
        cramped = lines.toList()
    }

    private fun failing(code: ErrorCode): (String) -> TranslationResult = { TranslationResult.Error("no", code) }

    private val leavesOut: (String) -> TranslationResult = { TranslationResult.Success(listOf(null)) }

    // Paid for whole but for one line too small to read: shown, and Retry pays for that line alone
    private suspend fun TestScope.shownCramped(answer: (String) -> TranslationResult, code: ErrorCode) {
        answersCramped(LONG)
        val shortens = shorten
        shorten = answer

        run() shouldBe PartResult.Failed(code, ofText = true)
        assertSoftly {
            failures shouldBe listOf(code)
            asked shouldBe listOf("page", LONG)
            lettered shouldBe listOf(listOf(LONG, "Two"))
            (shown.size to shownUnfinished.size) shouldBe (0 to 1)
            held() shouldBe shownUnfinished.single()
            isFinished() shouldBe false
        }

        shorten = shortens
        (run() is PartResult.Whole) shouldBe true
        assertSoftly {
            asked shouldBe listOf(LONG)
            shown.size shouldBe 1
            held() shouldBe null
            isFinished() shouldBe true
        }
    }

    @Test
    fun `a page whose shorter line the network cut off is shown, and Retry asks that line alone`() = runTest {
        shownCramped(failing(ErrorCode.NETWORK_ERROR), ErrorCode.NETWORK_ERROR)
    }

    @Test
    fun `a page whose shorter line met a limit is shown, and Retry asks that line alone`() = runTest {
        shownCramped(failing(ErrorCode.RATE_LIMITED), ErrorCode.RATE_LIMITED)
    }

    @Test
    fun `a page whose shorter line was left out is shown, and Retry asks that line alone`() = runTest {
        shownCramped(leavesOut, ErrorCode.BAD_ANSWER)
    }

    @Test
    fun `a page whose shorter line failed unexpectedly is shown, and Retry asks that line alone`() = runTest {
        shownCramped({ error("broken") }, ErrorCode.UNKNOWN)
    }

    // Nothing the page before left is there to show, so what is shown is the page drawn now
    @Test
    fun `a page nobody agreed to pay a shorter line for is shown, and nothing is sent`() = runTest {
        answersCramped(LONG)
        val shortens = shorten
        shorten = failing(ErrorCode.NETWORK_ERROR)
        val _ = run()
        root.root.walk().filter { it.extension == "webp" }.toList().forEach { it.delete() }

        val unasked = run(mayPay = false)

        assertSoftly {
            (unasked as? PartResult.Partial)?.reason shouldBe Reason.NOT_ASKED
            asked shouldBe emptyList()
            failures shouldBe emptyList()
            (shown.size to shownUnfinished.size) shouldBe (0 to 1)
            isFinished() shouldBe false
        }

        shorten = shortens
        (run() is PartResult.Whole) shouldBe true
        asked shouldBe listOf(LONG)
    }

    // An engine that replies and never shortens the line is paid for it twice at most: the page is then whole with the
    // line as it is. One that cannot be reached said nothing about the line, so it stays asked for
    @Test
    fun `a page whose line the engine never shortens is whole once it has replied so twice`() = runTest {
        val tooLong: (String) -> TranslationResult = { TranslationResult.Success(listOf("$it, and longer")) }
        val cases = listOf(
            Triple("still too long", tooLong, 1),
            Triple("left out", leavesOut, 2),
            Triple("garbled", failing(ErrorCode.BAD_ANSWER), 2),
            Triple("declined", failing(ErrorCode.DECLINED), 2),
            Triple("cut off", failing(ErrorCode.CUT_OFF), 2),
            Triple("no network", failing(ErrorCode.NETWORK_ERROR), null),
        )
        val before = pageAnswer
        cases.forEachIndexed { i, (case, answer, paid) ->
            pageAnswer = before
            answersCramped("$LONG $i")
            shorten = answer
            val _ = storage.forget(listOf(chapter)) {}
            val asks = mutableListOf<Int>()

            val whole = List(4) {
                (run() is PartResult.Whole).also { asks += asked.count { it.startsWith(LONG) } }
            }

            withClue(case) {
                whole shouldBe List(4) { paid != null && it + 1 >= paid }
                asks shouldBe List(4) { if (paid == null || it < paid) 1 else 0 }
            }
        }
    }

    // A queue whose chapters have [pages] pages each, no two alike
    private fun TestScope.queueOf(pages: Int): TranslationQueue {
        val paid = PaidRequests()
        val (translator, runs) = translator(paid) to runs(paid)
        val subject = mockk<QueueSubject> {
            every { type } returns StoredType.MANGA
            every { roles } returns setOf(EngineRole.TEXT)
            coEvery { plan(any()) } coAnswers {
                val id = firstArg<QueueEntry>().chapterId
                val nth = (id - chapter.chapterId).toInt()
                val plan = planned(if (nth == 0) chapter else chapter.copy(chapterId = id, chapterUrl = "/c$nth"))
                QueuePlan.Run(setOf(EngineRole.TEXT), "plan", { "plan" }, { false }) { caller ->
                    val parts =
                        List(pages) {
                            MangaPart(it, "page", "k$it", "r$it", WIDTH, HEIGHT) { imageOf(it + nth * pages) }
                        }
                    val run = translator.subject(plan, parts.asFlow(), pages, SourceHold {}, { _, _ -> }, {})
                    chapterOutcome(runs.run(run, caller).parts.values, pages, caller.wanted())
                }
            }
        }
        return TranslationQueue(
            listOf(subject),
            object : TranslationQueueStore {
                override suspend fun load() = emptyList<QueueEntry>()
                override suspend fun save(entries: List<QueueEntry>) = true
            },
            MutableStateFlow(false),
            MutableStateFlow(false),
            this,
            object : EngineSelection {
                override fun selected() = engine
            },
            payees = { payees.takeIf { charges } },
            isOn = { true },
            settingsVersion = { 0L },
            parallel = { 1 },
            wholeRun = { null },
            storage.taps,
            storage::forgetSpent,
        ) {}
    }

    // Named by the garbled page, the chapter's failure would lose it the retry the fault is worth, whichever page came
    // first. One that charges is never tried again unasked, so its tap pays for no page twice
    private suspend fun TestScope.garbledBesideNoNetwork(garbledFirst: Boolean, asks: Int, left: List<QueueState>) {
        online = true
        // A free engine is asked for a garbled page twice in a run
        val garbled = List(if (charges) 1 else 2) { "garbled" }
        val down = listOf("!NETWORK_ERROR")
        pageAnswers += if (garbledFirst) garbled + down else down + garbled
        val queue = queueOf(2)
        val agreed = payees.takeIf { charges }
        val _ = queue.enqueue(chapter.series, listOf(chapter.chapterId to 1L), tap = true, agreed = agreed)

        repeat(2) { queue.run() }

        queue.failed.value.map { it.state } shouldBe left
        asked.count { it == "page" } shouldBe asks
    }

    @Test
    fun `a garbled page before one the network failed leaves a free engine's chapter its one more try`() = runTest {
        charges = false
        garbledBesideNoNetwork(garbledFirst = true, asks = 5, left = emptyList())
    }

    @Test
    fun `a garbled page after one the network failed leaves a free engine's chapter its one more try`() = runTest {
        charges = false
        garbledBesideNoNetwork(garbledFirst = false, asks = 5, left = emptyList())
    }

    @Test
    fun `a garbled page beside one the network failed is paid for once, its chapter failed for the network`() =
        runTest {
            val left = listOf(QueueState.Failed.of(ErrorCode.NETWORK_ERROR))
            garbledBesideNoNetwork(garbledFirst = true, asks = 2, left)
        }

    // Its Retry pays for the runaway answer again, which the fault beside it must not hide
    @Test
    fun `a page cut off beside one the network failed is paid for once, its chapter failed as cut off`() = runTest {
        online = true
        pageAnswers += listOf("!NETWORK_ERROR", "!CUT_OFF")
        val queue = queueOf(2)
        val _ = queue.enqueue(chapter.series, listOf(chapter.chapterId to 1L), tap = true, agreed = payees)

        repeat(2) { queue.run() }

        queue.failed.value.map { it.state } shouldBe listOf(QueueState.Failed.of(ErrorCode.CUT_OFF))
        asked.count { it == "page" } shouldBe 2
    }

    // Its Retry asks the free reader again for nothing, so the fault is why, though the text engine charges
    @Test
    fun `a page a free reader cut off beside one the network failed fails its chapter for the network`() = runTest {
        online = true
        reader = Engine(isFree = true)
        pageAnswers += listOf("!CUT_OFF", "!CUT_OFF", "!NETWORK_ERROR")
        val queue = queueOf(2)
        val _ = queue.enqueue(chapter.series, listOf(chapter.chapterId to 1L), tap = true, agreed = payees)

        queue.run()

        queue.failed.value.map { it.state } shouldBe listOf(QueueState.Failed.of(ErrorCode.NETWORK_ERROR))
    }

    @Test
    fun `a page cut off beside one the network failed leaves a free engine's chapter its one more try`() = runTest {
        online = true
        charges = false
        pageAnswers += listOf("!CUT_OFF", "!CUT_OFF", "!NETWORK_ERROR")
        val queue = queueOf(2)
        val _ = queue.enqueue(chapter.series, listOf(chapter.chapterId to 1L), tap = true)

        repeat(2) { queue.run() }

        queue.failed.value shouldBe emptyList()
        asked.count { it == "page" } shouldBe 5
    }

    // A page left for the engine being stopped is no page waiting for a tap: queued again, it would be paid for again
    // under the tap that paid for it
    @Test
    fun `a queued chapter whose shorter lines run away fails, and is asked nothing more until a tap`() = runTest {
        answersCramped(LONG)
        val page = pageAnswer
        cramped = List(3) { "$LONG $it" }
        pageAnswers += cramped.map { page.replace(LONG, it) }
        // Past what a queue that keeps paying shows, the engine shortens, so the run ends
        shorten = { if (asked.count { it != "page" } > 6) leavesOut(it) else failing(ErrorCode.CUT_OFF)(it) }
        val queue = queueOf(3)
        val _ = queue.enqueue(
            chapter.series,
            listOf(chapter.chapterId to 1L),
            tap = true,
            agreed = payees,
        )

        repeat(2) { queue.run() }

        asked.filter { it != "page" } shouldBe cramped.take(2)
        queue.failed.value.map { it.state } shouldBe listOf(QueueState.Failed.of(ErrorCode.CUT_OFF))
    }

    // Each chapter's own tap counts one cut-off, so the queue's count alone stops the engine for the second's other pages
    @Test
    fun `a runaway across two queued chapters is asked for no page after the one that paused the queue`() = runTest {
        answersCramped(LONG)
        shorten = failing(ErrorCode.CUT_OFF)
        val queue = queueOf(3)
        val tapped = listOf(chapter.chapterId to 1L, chapter.chapterId + 1 to 2L)
        // One line a chapter, on its first page
        val whole = """{"boxes": []}"""
        pageAnswers += listOf(pageAnswer, whole, whole, pageAnswer, whole, whole)
        val _ = queue.enqueue(chapter.series, tapped, tap = true, agreed = payees)

        queue.run()

        queue.stoppedRunaway.first() shouldBe true
        asked.count { it == LONG } shouldBe 2
        asked.last() shouldBe LONG
    }

    // One run, two batches: a line the engine refused for the first is not paid for again for the second
    @Test
    fun `a line refused for one page is not asked again in the run for another, only on Retry`() = runTest {
        cramped = listOf(LONG)
        shorten = leavesOut
        val spec = ChapterJobSpec(chapter, emptyList(), engine, "engine", "ja", "en").stamped(storage.planStamp())
        val plan = MangaPageTranslator.Plan.Run(chapter, "ja", "en", "Engine", "", "decision", spec)
        val translator = translator(PaidRequests())
        suspend fun runs() = translator.subject(plan, flowOf(part), 2, SourceHold {}, { _, _ -> }, {}).let { subject ->
            val gate = SpendGate({ true }, record = Tap()) { true }
            List(2) { i ->
                val region = PageRegion(PageBox(0f, 0f, 1f, 1f), "あいう$i", "", letterBox = null)
                val page = Answered(
                    MangaPart(i, "page", "k$i", "r$i", WIDTH, HEIGHT) { image },
                    PageRead(listOf(region), BooleanArray(WIDTH * HEIGHT)),
                    PartResult.Whole(mapOf("あいう$i" to LONG), "Engine"),
                )
                (subject as MangaSubject).apply(listOf(page), gate).single().error
            }
        }

        runs() shouldBe List(2) { ErrorCode.BAD_ANSWER }
        asked shouldBe listOf(LONG)
        val _ = runs()
        asked shouldBe listOf(LONG, LONG)
    }

    // One line a request: a line the garbled first reply kept from being sent was never refused by the engine
    @Test
    fun `a line never sent is still asked for once the engine gave up on another`() = runTest {
        answersCramped(LONG, "Longer still")
        shorten = { if (it == LONG) failing(ErrorCode.BAD_ANSWER)(it) else TranslationResult.Success(listOf("Short")) }

        val runs = List(3) { (run() is PartResult.Whole) to asked.filter { it != "page" } }

        runs shouldBe listOf(false to listOf(LONG), true to listOf("Longer still", LONG), true to emptyList())
    }

    @Test
    fun `a page held whole before Translate again stays over one with a line left cramped`() = runTest {
        online = true
        val _ = run()
        val whole = shown.single()
        val _ = storage.renew(listOf(chapter), "en") {}
        answersCramped(LONG)
        shorten = failing(ErrorCode.NETWORK_ERROR)

        run() shouldBe PartResult.Failed(ErrorCode.NETWORK_ERROR, ofText = true)

        assertSoftly {
            shownUnfinished shouldBe listOf(whole)
            held() shouldBe whole
            root.root.walk().filter { it.isFile && it.extension == "webp" }.count() shouldBe 1
        }
    }

    // Both drawn in one draw, their lines asked at once
    @Test
    fun `a line left cramped holds back only the page it is on`() = runTest {
        cramped = listOf(LONG)
        shorten = leavesOut
        val spec = ChapterJobSpec(chapter, emptyList(), engine, "engine", "ja", "en").stamped(storage.planStamp())
        val plan = MangaPageTranslator.Plan.Run(chapter, "ja", "en", "Engine", "", "decision", spec)
        val subject = translator(PaidRequests()).subject(plan, flowOf(part), 1, SourceHold {}, { _, _ -> }, {})
        val pages = listOf(LONG, "Short").mapIndexed { i, line ->
            val region = PageRegion(PageBox(0f, 0f, 1f, 1f), "あいう$i", "", letterBox = null)
            Answered(
                MangaPart(i, "page", "k$i", "r$i", WIDTH, HEIGHT) { image },
                PageRead(listOf(region), BooleanArray(WIDTH * HEIGHT)),
                PartResult.Whole(mapOf("あいう$i" to line), "Engine"),
            )
        }

        val applied = (subject as MangaSubject).apply(pages, SpendGate({ true }) { true })

        applied.map { it is PartResult.Whole } shouldBe listOf(false, true)
    }

    // The phone full as the engine answers the first line
    private suspend fun TestScope.shortenedWithNoRoom(whole: Boolean, asks: List<String>, retried: List<String>) {
        shorten = {
            cache.full = !online
            TranslationResult.Success(listOf(it.take(3)))
        }

        run().error shouldBe ErrorCode.STORAGE_FAILED
        asked shouldBe listOf("page") + asks
        (shown.size to shownUnfinished.size) shouldBe if (whole) 1 to 0 else 0 to 1

        cache.full = false
        online = true
        (run() is PartResult.Whole) shouldBe true
        asked shouldBe retried
    }

    @Test
    fun `a page whose shorter line could not be stored is kept with it, and Retry asks nothing`() = runTest {
        answersCramped(LONG)
        shortenedWithNoRoom(whole = true, asks = cramped, retried = emptyList())
    }

    @Test
    fun `a page a shorter line went unasked for is shown, and Retry asks that line alone`() = runTest {
        answersCramped(LONG, "Longer still")
        shortenedWithNoRoom(whole = false, asks = cramped.take(1), retried = cramped.drop(1))
    }

    // Whether [page] is drawn from its record rather than read again
    private suspend fun MangaSubject.isRecorded(page: MangaPart) =
        (
            (
                read(
                    listOf(page),
                    SpendGate({
                        true
                    }, keptOnly = true) { true },
                ).single() as? PartRead.Ok
                )?.read?.recorded
            ) ==
            true

    // The reply in hand serves its page, and nothing after it is asked, as nothing could keep that either. What the folder
    // takes is not asked for again; what nothing kept is
    private suspend fun TestScope.fullDatabase(first: List<String>, retried: List<String>) {
        cache.full = true

        val result = run()
        assertSoftly {
            result.error shouldBe ErrorCode.STORAGE_FAILED
            failures shouldBe listOf(ErrorCode.STORAGE_FAILED)
            asked shouldBe first
            (shown.size to shownUnfinished.size) shouldBe (0 to 1)
            lettered.size shouldBe 1
            isFinished() shouldBe false
        }

        cache.full = false
        online = true
        (run() is PartResult.Whole) shouldBe true
        asked shouldBe retried
        isFinished() shouldBe true
    }

    @Test
    fun `a page read with the database full is shown from its one reply, which nothing kept`() = runTest {
        pageAnswer = pageAnswer.replace("あ", "か").replace("Two", "")
        fullDatabase(listOf("page"), listOf("page", "again 1"))
    }

    @Test
    fun `a page whose one reply reads it whole is recorded with the database full, and Retry asks nothing`() = runTest {
        pageAnswer = pageAnswer.replace("あ", "か")
        fullDatabase(listOf("page"), emptyList())
    }

    @Test
    fun `a page read with the database full asks no shorter line, which Retry asks alone`() = runTest {
        answersCramped(LONG)
        fullDatabase(listOf("page"), cramped)
    }

    // As after a rate limit, what a check never read again keeps its first reading, which is paid for
    @Test
    fun `a page still to be checked is kept from its first reading with the database full`() = runTest {
        fullDatabase(listOf("page"), emptyList())
    }

    // Whether a page read whole is held from before cannot be told, and no page paid for is hidden for that
    @Test
    fun `a first reading is shown though the folder went away while it was read`() = runTest {
        onAsk = {
            unreadable = true
            refuses = Refused.entries.toSet()
        }

        run() shouldBe PartResult.Failed(ErrorCode.STORAGE_FAILED)

        shownUnfinished.size shouldBe 1
    }

    // It is worth more than the page from before Translate again, which stays the one kept
    @Test
    fun `a page read whole the folder cannot take is shown over the one held before Translate again`() = runTest {
        online = true
        val _ = run()
        val before = shown.single()
        val _ = storage.renew(listOf(chapter), "en") {}
        refuses = Refused.entries.toSet()

        run() shouldBe PartResult.Failed(ErrorCode.STORAGE_FAILED)

        // The one held, then the one read now
        shownUnfinished.size shouldBe 2
        held() shouldBe before
    }

    // Kept as a page left as it was, it would show its original for good and hide why
    @Test
    fun `a cut off page with nothing read on it is neither shown nor kept, and says why`() = runTest {
        pageAnswer = """{"boxes": [{"n": 1, "kind": "speech", "text": "", "translation": ""}]}"""
        cutCrop = "again 1"

        val result = run()

        result shouldBe PartResult.Failed(ErrorCode.NETWORK_ERROR)
        (shownUnfinished to held()) shouldBe (emptyList<List<Byte>>() to null)
    }

    // Deleted while its last question was out, the one cut off, it must not come back
    @Test
    fun `a page cut off after its translation was deleted is neither shown nor kept`() = runTest {
        onAsk = { if (crops.size == 2) storage.forget(listOf(chapter)) {} }

        val result = run()

        (result as PartResult.Partial).reason shouldBe Reason.SETTINGS_CHANGED
        (shownUnfinished to held()) shouldBe (emptyList<List<Byte>>() to null)
    }

    // Read again alone it comes back as it is too, which is all there is to say of it
    @Test
    fun `a bubble of sound marks handed back is lettered as its punctuation, its page whole`() = runTest {
        pageAnswer = pageAnswer.replace("あやゆよわ", "……っ！").replace("Two", "……っ！").replace("あいうえお", "かきくけこ")
        cropAnswer = """{"original": "……っ！", "text": "……っ！", "translation": "……っ！"}"""

        val result = run()

        lettered shouldBe listOf(listOf("One", "……！"))
        (result is PartResult.Whole) shouldBe true
        isFinished() shouldBe true
    }

    // The first bubble's check cut off, its first reading and the gasp both show
    @Test
    fun `a bubble of sound marks handed back is lettered though its page is short of another`() = runTest {
        pageAnswer = pageAnswer.replace("あやゆよわ", "……っ！").replace("Two", "……っ！")
        cutCrop = "again 1"

        run() shouldBe PartResult.Failed(ErrorCode.NETWORK_ERROR)

        lettered shouldBe listOf(listOf("One", "……！"))
    }

    // Its page read again, as after an update that asks no more about such a bubble
    @Test
    fun `a bubble of sound marks answered in words before keeps them, asking nothing more about it`() = runTest {
        val gasp = pageAnswer.replace("あやゆよわ", "……っ！").replace("Two", "……っ！")
        pageAnswer = pageAnswer.replace("あやゆよわ", "かかかかか").replace("Two", "")
        cropAnswer = """{"text": "……っ！", "translation": "Ngh!"}"""
        val _ = run()
        cache.rows.values.remove(pageAnswer) shouldBe true
        pageAnswer = gasp

        run() shouldBe PartResult.Failed(ErrorCode.NETWORK_ERROR)

        lettered shouldBe listOf(listOf("One", "Ngh!"))
        asked shouldBe listOf("page", "again 2")
    }

    // Asked about, it would be paid for, and a fault there would leave a finished page unfinished
    @Test
    fun `a bubble of sound marks lettered in words kept for it is not checked`() = runTest {
        val gasp = pageAnswer.replace("あいうえお", "かきくけこ").replace("あやゆよわ", "……っ！").replace("Two", "……っ！")
        pageAnswer = pageAnswer.replace("あやゆよわ", "かかかかか").replace("Two", "")
        cropAnswer = """{"text": "……っ！", "translation": "Ngh!"}"""
        val _ = run()
        cache.rows.values.remove(pageAnswer) shouldBe true
        pageAnswer = gasp
        doubted = "っ"
        cutCrop = "again 3"

        (run() is PartResult.Whole) shouldBe true

        lettered shouldBe listOf(listOf("One", "Ngh!"))
        asked shouldBe listOf("page")
    }

    @Test
    fun `a bubble of sound marks its page's read lettered in words is checked`() = runTest {
        pageAnswer = pageAnswer.replace("あいうえお", "かきくけこ").replace("あやゆよわ", "……っ！")
        doubted = "っ"
        online = true

        val _ = run()

        asked shouldBe listOf("page", "again 1")
    }

    // Drawn, the page would read as partly translated, in an export too
    @Test
    fun `a page with nothing lettered but a bubble of sound marks is left as it was`() = runTest {
        pageAnswer = pageAnswer.replace("あいうえお", "……っ！").replace("One", "……っ！").replace("あやゆよわ", "かかかかか")
            .replace("Two", "")
        cutCrop = "again 1"

        run() shouldBe PartResult.Failed(ErrorCode.NETWORK_ERROR)

        lettered shouldBe emptyList()
        held() shouldBe null
    }

    @Test
    fun `an unfinished page stays over a reading with a bubble of sound marks for one of its lines`() = runTest {
        val _ = run()
        val full = shownUnfinished.single()
        val _ = storage.renew(listOf(chapter), "en") {}
        crops.clear()
        pageAnswer = pageAnswer.replace("あやゆよわ", "……っ！").replace("Two", "……っ！")
        cutCrop = "again 1"

        run() shouldBe PartResult.Failed(ErrorCode.NETWORK_ERROR)

        held() shouldBe full
    }

    // A name of the page's first line, spelled [own] and shown as [preferred]
    private fun naming(own: String, preferred: String) =
        NameSpellings(listOf(SpelledName("かいう", setOf(own, preferred), preferred, own)))

    private val respelled = naming("Leon", "Reon")

    // A page answered whole in one reply, with a name the group spells another way
    private fun answersLeon() {
        pageAnswer = pageAnswer.replace("あ", "か").replace("One", "Is Leon here")
    }

    private fun filesOnDisk() =
        root.root.walk().filter { it.isFile }.associate { it.name to it.readBytes().toList() }

    private fun pagesOnDisk() = filesOnDisk().filterKeys { it.endsWith(".webp") }

    private fun recordsOnDisk() = filesOnDisk().filterKeys { it.startsWith("read.") }

    @Test
    fun `a merge draws a kept page again from its record in the other spelling, an unmerge back, free`() =
        runTest {
            answersLeon()
            (run() is PartResult.Whole) shouldBe true
            val (pages, records) = pagesOnDisk() to recordsOnDisk()

            spellings = respelled
            val merged = run(mayPay = false)
            assertSoftly {
                (merged is PartResult.Whole) shouldBe true
                asked shouldBe emptyList()
                lettered shouldBe listOf(listOf("Is Reon here", "Two"))
                recordsOnDisk() shouldBe records
            }
            val _ = run(mayPay = false)
            withClue("opened again") { (lettered.size to shown.size) shouldBe (0 to 1) }

            spellings = NameSpellings()
            val _ = run(mayPay = false)
            assertSoftly {
                asked shouldBe emptyList()
                lettered shouldBe listOf(listOf("Is Leon here", "Two"))
                (pagesOnDisk() to recordsOnDisk()) shouldBe (pages to records)
            }
        }

    // Named, read, drawn and stored as today
    @Test
    fun `a page no spelling changes is kept byte for byte as in a series alone, and never drawn again`() = runTest {
        answersLeon()
        val _ = run()
        val alone = filesOnDisk()

        spellings = naming("Myra", "Mira")
        val _ = run(mayPay = false)
        withClue("merged since") { (lettered.size to filesOnDisk()) shouldBe (0 to alone) }

        val _ = storage.forget(listOf(chapter)) {}
        cache.clear()
        val _ = run()
        withClue("merged from the start") { filesOnDisk() shouldBe alone }
    }

    // A record the folder cannot hand over is no reason to hide the page kept beside it, nor to read it again
    @Test
    fun `a page whose record cannot be read is shown in the spelling it was drawn in`() = runTest {
        answersLeon()
        val _ = run()
        val page = pagesOnDisk()
        spellings = respelled
        unreadableRecords = true

        val merged = run()

        assertSoftly {
            (merged is PartResult.Whole) shouldBe true
            (asked to shown.size) shouldBe (emptyList<String>() to 1)
            pagesOnDisk() shouldBe page
        }
    }

    @Test
    fun `a page with no record left stands in the spelling it was drawn in, and is not read again`() = runTest {
        answersLeon()
        val _ = run()
        val page = pagesOnDisk()
        root.root.walk().filter { it.name.startsWith("read.") }.toList().forEach { it.delete() }
        storage = started()

        spellings = respelled
        val merged = run()

        assertSoftly {
            (merged is PartResult.Whole) shouldBe true
            (asked to lettered) shouldBe (emptyList<String>() to emptyList<List<String>>())
            pagesOnDisk() shouldBe page
        }
    }

    // Its key holds the spelling, which nothing but its note tells once the series is alone
    @Test
    fun `a page kept in the merged spelling is found after an unmerge with its record gone`() = runTest {
        answersLeon()
        spellings = respelled
        val _ = run()
        root.root.walk().filter { it.name.startsWith("read.") }.toList().forEach { it.delete() }
        storage = started()

        spellings = NameSpellings()
        val _ = run()

        (lettered.size to shown.size) shouldBe (0 to 1)
    }

    // Engines change and a page paid for stands, whatever names it was drawn with
    @Test
    fun `a page kept in the merged spelling stands, credited as before, once the engine is changed`() = runTest {
        answersLeon()
        spellings = respelled
        val _ = run()

        picked = "Other"
        val stood = run()

        (lettered.size to (stood as? PartResult.Whole)?.engine) shouldBe (0 to "Engine")
    }

    // The queue learned a name after the reader planned, and put its page in place of the reader's
    @Test
    fun `a reader planned before a name was learned still finds the page the queue drew with it`() = runTest {
        answersLeon()
        val _ = run()
        val reading = planned()
        spellings = respelled
        val _ = run()

        val part = MangaPart(0, "page", "k", "r", WIDTH, HEIGHT) { image }

        translator(PaidRequests()).previousPage(reading, part).keptBytes()?.toList() shouldBe
            pagesOnDisk().values.single()
    }

    // Read across a line break inside the name
    @Test
    fun `each line of a page is respelled by its own original`() = runTest {
        pageAnswer =
            pageAnswer.replace("あ", "か").replace("かいう", "か いう").replace("One", "say Leon!").replace("Two", "has Leon?")
        spellings = respelled

        val _ = run()

        lettered shouldBe listOf(listOf("say Reon!", "has Leon?"))
    }

    @Test
    fun `a line respelled as another on its page already reads still tells the page apart`() = runTest {
        pageAnswer = pageAnswer.replace("あ", "か").replace("One", "say Leon!").replace("Two", "say Reon!")
        val _ = run()
        val alone = pagesOnDisk().keys

        spellings = respelled
        val _ = run()

        lettered shouldBe listOf(listOf("say Reon!", "say Reon!"))
        pagesOnDisk().keys.any { it in alone } shouldBe false
    }

    // Its font gone, the page is keyed by the bundled one's, and by the old one's among those gone. Nothing can draw it
    // in that font again, so a merge or an unmerge leaves it in the names it has
    @Test
    fun `a page stands once its font is gone, whichever spelling it is in`() = runTest {
        answersLeon()
        val merges = listOf(NameSpellings(), respelled)
        for (drawn in merges) {
            for (since in merges) {
                spellings = drawn
                val _ = run()
                val part = MangaPart(0, "page", "bundled", "r", WIDTH, HEIGHT, goneKeys = listOf("k")) { image }

                spellings = since
                val kept = translator(PaidRequests()).kept(planned(), part, storage.session())

                withClue("drawn in $drawn, now $since") {
                    kept.keptBytes()?.toList() shouldBe pagesOnDisk().values.single()
                }
            }
        }
    }

    // Its shorter English is let go of as the cache fills, and is never paid for again
    @Test
    fun `a line drawn shorter stays so in any spelling and font, nothing sent once the cache let it go`() = runTest {
        answersLeon()
        shorten = { TranslationResult.Success(listOf("say Leon!")) }
        cramped = listOf("Is Leon here", "Is Reon here")
        val _ = run()
        val records = recordsOnDisk()

        suspend fun drawnAgain(): Pair<List<String>, List<List<String>>> {
            cache.clear()
            withClue("drawn whole") { (run() is PartResult.Whole) shouldBe true }
            return asked.toList() to lettered.toList()
        }
        spellings = respelled
        withClue("merged") { drawnAgain() shouldBe (emptyList<String>() to listOf(listOf("say Reon!", "Two"))) }
        spellings = NameSpellings()
        withClue("unmerged") { drawnAgain() shouldBe (emptyList<String>() to listOf(listOf("say Leon!", "Two"))) }
        font = "other"
        withClue("another font") { drawnAgain() shouldBe (emptyList<String>() to listOf(listOf("say Leon!", "Two"))) }
        recordsOnDisk() shouldBe records
    }

    @Test
    fun `a line only the series' spelling cramps is lettered in the engine's, asking nothing`() = runTest {
        answersLeon()
        cramped = listOf("Is Leioonna here")
        spellings = naming("Leon", "Leioonna")

        run() shouldBe PartResult.Whole(emptyMap(), "Engine")

        (asked to lettered) shouldBe (listOf("page") to listOf(listOf("Is Leon here", "Two")))
    }

    // Drawn before its record kept what was paid for, or by an engine that would not shorten then
    @Test
    fun `a page with a cramped line and nothing shorter kept is whole in another spelling, asking nothing`() = runTest {
        answersLeon()
        shortens = false
        cramped = listOf("Is Leon here", "Is Reon here")
        val _ = run()

        shortens = true
        spellings = respelled
        val merged = run()

        assertSoftly {
            (merged is PartResult.Whole) shouldBe true
            (asked to lettered) shouldBe (emptyList<String>() to listOf(listOf("Is Reon here", "Two")))
        }
    }

    // Drawn before a record kept what was paid for, with the line in the cache still
    @Test
    fun `a page whose record lacks its shorter line has the kept one in another spelling, asking nothing`() = runTest {
        answersLeon()
        shorten = { TranslationResult.Success(listOf("say Leon!")) }
        cramped = listOf("Is Leon here", "Is Reon here")
        val merges = mapOf(NameSpellings() to "say Leon!", respelled to "say Reon!")
        for (drawn in merges.keys) {
            val since = merges.keys.single { it != drawn }
            val _ = storage.forget(listOf(chapter)) {}
            cache.clear()
            spellings = drawn
            val _ = run()
            root.root.walk().filter { it.name.startsWith("read.") }.toList().forEach { record ->
                val kept = record.readText()
                val old = kept.replace(Regex(",\"shorter\":\"[^\"]*\""), "")
                withClue("holds one") { old shouldNotBe kept }
                record.writeText(old)
            }
            storage = started()

            spellings = since
            val again = run(mayPay = false)

            withClue("drawn in $drawn, now $since") {
                (again is PartResult.Whole) shouldBe true
                (asked to lettered) shouldBe (emptyList<String>() to listOf(listOf(merges[since], "Two")))
            }
        }
    }

    // Drawn beside a page read anew that holds the same line, whose question is that page's alone
    @Test
    fun `a page drawn in another spelling stays whole beside one whose shorter line failed`() = runTest {
        shorten = leavesOut
        suspend fun drawn(names: NameSpellings, pages: List<Int>): List<PartResult> {
            spellings = names
            val subject = translator(PaidRequests())
                .subject(planned(), flowOf(part), 1, SourceHold {}, { _, _ -> }, {})
            val read = pages.map { i ->
                val region = PageRegion(PageBox(0f, 0f, 1f, 1f), "かいう", "Is Leon here", letterBox = null)
                Answered(
                    MangaPart(i, "page", "k$i", "r$i", WIDTH, HEIGHT) { image },
                    PageRead(listOf(region), BooleanArray(WIDTH * HEIGHT), recorded = i == 0 && pages.size > 1),
                    PartResult.Whole(mapOf("かいう" to "Is Leon here"), "Engine"),
                )
            }
            return (subject as MangaSubject).apply(read, SpendGate({ true }) { true })
        }
        val _ = drawn(NameSpellings(), listOf(0))
        cramped = listOf("Is Leon here", "Is Reon here")

        val both = drawn(respelled, listOf(0, 1))

        (both.map { it is PartResult.Whole } to lettered.last()) shouldBe
            (listOf(true, false) to listOf("Is Reon here"))
    }

    // Kept, a later draw would have to pay for the line again
    @Test
    fun `a page whose shorter line its record could not take is shown but not kept`() = runTest {
        answersLeon()
        cramped = listOf("Is Leon here")
        shorten = {
            refuses = setOf(Refused.RECORD)
            TranslationResult.Success(listOf("say Leon!"))
        }

        run() shouldBe PartResult.Failed(ErrorCode.STORAGE_FAILED)

        (shown.size to shownUnfinished.size) shouldBe (0 to 1)
    }

    // Its record was written before the run was stopped, and the note still names the page before it
    @Test
    fun `a page read again and not yet drawn is credited to the engine that read it`() = runTest {
        answersLeon()
        val _ = run()
        val plan = planned()
        val note = KeptNote(PageNotes.underOf(plan), "k", "Backup").encoded()
        val key = KeptNote.ofPage(0, "page", cleaned = false)
        val _ = storage.session().write(chapter, "en", mapOf(key to note), plan.text.stamp)
        val _ = storage.renew(listOf(chapter), "en") {}
        refuses = setOf(Refused.PAGE)
        val _ = run()
        refuses = emptySet()

        (run() as? PartResult.Whole)?.engine shouldBe "Engine"
    }

    // The app was killed between the two, so the note names the page before the last one drawn
    @Test
    fun `a page drawn in another spelling and not yet noted is found once the engine is changed`() = runTest {
        answersLeon()
        spellings = respelled
        val _ = run()
        withClue("opened again") { (run() is PartResult.Whole) shouldBe true }
        val noted = root.root.walk().filter { it.isFile && !it.name.endsWith(".webp") }.associateWith { it.readBytes() }
        spellings = naming("Leon", "Lion")
        val _ = run()
        noted.forEach { (file, bytes) -> file.writeBytes(bytes) }
        storage = started()

        picked = "Other"
        val stood = run()

        (asked to (stood as? PartResult.Whole)?.engine) shouldBe (emptyList<String>() to "Engine")
    }

    @Test
    fun `a page drawn again in another spelling is still credited to the engine that answered it`() = runTest {
        answersLeon()
        val _ = run()
        val plan = planned()
        val note = KeptNote(PageNotes.underOf(plan), "k", "Backup").encoded()
        val key = KeptNote.ofPage(0, "page", cleaned = false)
        val _ = storage.session().write(chapter, "en", mapOf(key to note), plan.text.stamp)

        spellings = respelled
        val drawn = run()
        val opened = run()

        listOf(drawn, opened).map { (it as? PartResult.Whole)?.engine } shouldBe listOf("Backup", "Backup")
    }

    @Test
    fun `a shorter line is asked for in the engine's spelling and drawn in the series'`() = runTest {
        answersLeon()
        shorten = { TranslationResult.Success(listOf("say Leon!")) }
        spellings = respelled
        cramped = listOf("Is Leon here", "Is Reon here", "Is Lion here")

        val _ = run()
        withClue("paid once") {
            (asked - "page" to shortened) shouldBe (listOf("Is Leon here") to listOf("say Leon!"))
            lettered shouldBe listOf(listOf("say Reon!", "Two"))
        }

        spellings = naming("Leon", "Lion")
        val _ = run()
        withClue("another member leads") {
            (asked to lettered) shouldBe (emptyList<String>() to listOf(listOf("say Lion!", "Two")))
        }
    }

    // A page model gone, nothing can be drawn, and an export reads what is kept
    @Test
    fun `a page waiting to be drawn in another spelling is shown in the one it has`() = runTest {
        answersLeon()
        val _ = run()
        val page = pagesOnDisk().values.single()
        spellings = respelled
        val plan = planned()
        val translator = translator(PaidRequests())
        val part = MangaPart(0, "page", "k", "r", WIDTH, HEIGHT) { image }

        translator.kept(plan, part, storage.session()) shouldBe KeptPage.None
        translator.previousPage(plan, part).keptBytes()?.toList() shouldBe page
    }

    private companion object {
        const val LONG = "Far too long"
        const val WIDTH = 400
        const val HEIGHT = 560
        val FOUND = Detection(
            BooleanArray(WIDTH * HEIGHT),
            listOf(Box(60, 100, 90, 260), Box(300, 300, 330, 460)),
            listOf(Box(30, 70, 120, 290), Box(270, 270, 360, 490)),
        )
    }
}
