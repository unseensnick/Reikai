@file:OptIn(EngineTransport::class)

package reikai.translate.page

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import reikai.domain.entry.EntryId
import reikai.domain.translate.NameSpellings
import reikai.domain.translate.SpelledName
import reikai.translate.Answered
import reikai.translate.ChapterJobSpec
import reikai.translate.ChapterTranslationResult.Reason
import reikai.translate.KeptPage
import reikai.translate.PageWrite
import reikai.translate.PaidRequests
import reikai.translate.PartRead
import reikai.translate.PartResult
import reikai.translate.SpendGate
import reikai.translate.Stopped
import reikai.translate.TranslatedChapter
import reikai.translate.TranslationStorage
import reikai.translate.engine.BoxStyle
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.keptBytes
import reikai.translate.page.free.Detection
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.letter.LetterPainter
import reikai.translate.page.model.PageModel
import reikai.util.resetVirtualDispatchers
import reikai.util.restubDefaultDispatcher
import reikai.util.virtualDispatchers
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs

/**
 * How often a batch loads the phone's models and decodes its pages: once for the batch, a strip's seams and Check
 * readings' votes included, since every session opens for one pipeline call's step and closes with it. ONNX Runtime
 * has no desktop library, so the work on the models is stood in for where it starts and each start counted.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneModelLoadsTest {

    private val fileOf: (PageModel) -> File = { File(it.name) }

    // Each open of Check readings' four recognisers, and each pipeline read and draw, which open their models anew
    private var checkOpens = 0
    private var reads = 0
    private var draws = 0

    // Each pipeline read of a seam band and whether each drawing may ask for shorter lines. Runs racing on one strip:
    // a read call waits for its [hold], a band [failsBand]'s call reads fails as one that keeps nothing, a page in
    // [failsPage] fails, and the read call [stalls] waits until cancelled with its due never done; each call's pixels
    // are noted by call
    private var bandReads = 0
    private val shortens = mutableListOf<Boolean>()
    private var readCalls = 0
    private val holds = mutableMapOf<Int, CompletableDeferred<Unit>>()
    private val pixels = mutableMapOf<Int, List<Long>>()
    private var failsBand = 0
    private var bandFailure: Exception = IllegalStateException("unread")

    // What each page reads as its own, beside its bands
    private var ownRegions = emptyList<PageRegion>()
    private val failsPage = mutableSetOf<Int>()
    private var stalls = 0

    // Each band read with a line across its seam, its second reading cut off by the network
    private var cutsBands = false

    // Each band read with text across its seam that nothing could read
    private var unreadBands = false

    // Each band read with a spot across its seam whose own read found no text
    private var emptyBands = false

    // What such a band reads beside it, across no seam
    private var besideSpot = emptyList<PageRegion>()

    // The first look for a seam's record answers what it found, then waits for this before handing it back; a keep of
    // [slowKeep]'s seam record waits for [keeping]
    private var seamLook: CompletableDeferred<Unit>? = null
    private var slowKeep: String? = null

    // Records and pages the folder will not take, by key
    private val refusedRecords = mutableSetOf<String>()
    private val refusedPages = mutableSetOf<String>()
    private val shownOnly = mutableListOf<Int>()
    private val keeping = CompletableDeferred<Unit>()

    @Before
    fun setUp() {
        virtualDispatchers()
        mockkObject(ReadingCheck.Companion)
        every { ReadingCheck.opened(any(), any()) } answers {
            checkOpens++
            mockk { every { vote(any(), any(), any(), any(), any()) } returns Vote({ 0 }) }
        }
        mockkObject(LetterPainter.Companion)
        every { LetterPainter.bundled(any()) } returns LetterPainter(Typeface.DEFAULT)
        every { LetterPainter.bundledDrawn(any()) } returns LetterPainter(Typeface.DEFAULT)
        restubDefaultDispatcher()
    }

    @After
    fun tearDown() {
        unmockkAll()
        resetVirtualDispatchers()
    }

    @Test
    fun `Check readings opens its recognisers once for a batch's votes, a strip's tiles included`() = runTest {
        val phone = PhoneLock()
        val pipeline = PagePipeline(
            fileOf,
            mockk(),
            mockk(),
            raw = true,
            RegionKind.entries.toSet(),
            phone,
            HeapShares(Long.MAX_VALUE),
        )
        val engine = object : ReadsImages {
            override val boxes = BoxStyle.PIXELS

            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String) = WORD
        }
        val reader = LedPageReader(engine.questions(), checks = true)
        // One line of lettering in a bubble at the middle of each page or tile
        val detecting: (session: (PageModel) -> ai.onnxruntime.OrtSession) -> (Raster) -> Detection = {
            { page ->
                val mid = page.height / 2
                Detection(
                    BooleanArray(page.width * page.height),
                    listOf(Box(40, mid - 30, 60, mid + 30)),
                    listOf(Box(20, mid - 50, 80, mid + 50)),
                )
            }
        }
        // A page, then a strip read as three tiles
        val pages = listOf(white(100, 200), white(100, 500))

        val read = pipeline.read(reader, detecting, 2, { 1L }, { pages[it] }, phone.due()) { false }

        read.map { it.getOrThrow().regions.isNotEmpty() } shouldBe listOf(true, true)
        checkOpens shouldBe 1
    }

    // Page records and files kept by index and key, as the folder keeps them
    private val records = mutableMapOf<Pair<Int, String>, ByteArray>()
    private val files = mutableMapOf<Pair<Int, String>, ByteArray>()
    private val session = mockk<TranslationStorage.Session> {
        coEvery { readRecord(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            val found = records[arg<Int>(2) to arg<String>(3)]?.let(KeptPage::of) ?: KeptPage.None
            val look = seamLook?.takeIf { arg<String>(3) in seamRecords }
            if (look != null) {
                seamLook = null
                look.await()
            }
            found
        }
        coEvery { pageKeys(any(), any(), any()) } answers {
            files.keys.filter { it.first == arg<Int>(2) }.map { it.second }
        }
        coEvery { writeRecord(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            if (arg<String>(3) == slowKeep) keeping.await()
            if (arg<String>(3) in refusedRecords) return@coAnswers PageWrite.NOT_STORED
            records[arg<Int>(2) to arg<String>(3)] = arg(6)
            PageWrite.KEPT
        }
        coEvery { readPage(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            files[arg<Int>(2) to arg<String>(3)]?.let(KeptPage::of) ?: KeptPage.None
        }
        coEvery { writeUnfinishedPage(any(), any(), any(), any(), any(), any(), any()) } returns PageWrite.NOT_STORED
        coEvery { previousPage(any(), any(), any(), any(), any(), any()) } returns KeptPage.None
        coEvery { wholePage(any(), any(), any(), any(), any(), any()) } returns KeptPage.None
        coEvery { heldRecord(any(), any(), any(), any(), any()) } returns KeptPage.None
        coEvery { writePage(any(), any(), any(), any(), any(), any(), any()) } answers {
            if (arg<String>(3) in refusedPages) return@answers PageWrite.NOT_STORED
            files[arg<Int>(2) to arg<String>(3)] = arg(6)
            PageWrite.KEPT
        }
    }

    private val chapter = TranslatedChapter(EntryId.Manga(1), 7, "2", "T", "C", "/c")

    // The phone's own reader, which reads on the models alone
    private val run = MangaPageTranslator.Plan.Run(
        chapter,
        "ja",
        "en",
        "Engine",
        "",
        DECISION,
        ChapterJobSpec(chapter, emptyList(), mockk(relaxed = true), "engine", "ja", "en"),
    )

    private val gate = SpendGate({ true }, mayPay = { true })

    private fun translator() = MangaPageTranslator(
        mockk(relaxed = true),
        mockk(),
        mockk(),
        mockk(),
        mockk { every { fileOf(any()) } answers { fileOf(firstArg()) } },
        mockk(),
        mockk(),
        mockk(),
        PaidRequests(),
    )

    // The pipeline MangaPageTranslator builds, each call counted: a read finds no text, a draw marks one pixel
    private fun hold(call: Int) = CompletableDeferred<Unit>().also { holds[call] = it }

    private fun countPipelineCalls() {
        mockkConstructor(PagePipeline::class)
        coEvery { anyConstructed<PagePipeline>().readOnPhone(any(), any(), any(), any(), any(), any()) } coAnswers {
            reads++
            val call = ++readCalls
            val page = arg<suspend (Int) -> Raster>(3)
            if (call == stalls) awaitCancellation()
            arg<PhoneLock.Due>(4).done()
            pixels[call] = List(arg<Int>(1)) { arg<(Int) -> Long>(2)(it) }
            holds[call]?.await()
            List(arg<Int>(1)) { i ->
                val raster = page(i)
                val band = raster.height != HEIGHT
                if (band) bandReads++
                // A strip page is told by its first pixel's gray, its index
                if (band && call == failsBand) {
                    Result.failure(bandFailure)
                } else if (!band && (raster.argb[0] and 0xFF) in failsPage) {
                    Result.failure(IllegalStateException("unread"))
                } else if (band && cutsBands) {
                    val across = PageRegion(PageBox(0.2f, 0.4f, 0.8f, 0.6f), WORD, "", null)
                    val cutOff = TranslationFailure("offline", ErrorCode.NETWORK_ERROR)
                    Result.success(
                        PageRead(listOf(across), BooleanArray(raster.width * raster.height), cutOff = cutOff),
                    )
                } else if (band && emptyBands) {
                    val across = PageRegion(PageBox(0.2f, 0.4f, 0.8f, 0.6f), "口", "", null, foundEmpty = true)
                    Result.success(PageRead(besideSpot + across, BooleanArray(raster.width * raster.height)))
                } else if (band && unreadBands) {
                    val across = PageRegion(PageBox(0.2f, 0.4f, 0.8f, 0.6f), "", "", null, unread = true)
                    Result.success(PageRead(listOf(across), BooleanArray(raster.width * raster.height)))
                } else {
                    val own = ownRegions.takeUnless { band }.orEmpty()
                    Result.success(PageRead(own, BooleanArray(raster.width * raster.height)))
                }
            }
        }
        coEvery { anyConstructed<PagePipeline>().draw(any(), any(), any(), any()) } coAnswers {
            draws++
            shortens += arg<List<PagePipeline.Drawing>>(1).map { it.shortens }
            arg<List<PagePipeline.Drawing>>(1).map { drawing ->
                val raster = drawing.raster()
                val bitmap = Bitmap.createBitmap(raster.width, raster.height, Bitmap.Config.ARGB_8888)
                bitmap.setPixels(raster.argb, 0, raster.width, 0, 0, raster.width, raster.height)
                bitmap.setPixel(raster.width / 2, raster.height / 2, Color.RED)
                drawing.worded { it in cramped }.lines(emptyMap()).forEachIndexed { i, line ->
                    val box = drawing.regions[i].box.inPixels(raster.width, raster.height)
                    val shade = Paint().apply { color = greyOf(line.text).let { Color.rgb(it, it, it) } }
                    Canvas(bitmap).drawRect(Rect(box.left, box.top, box.right, box.bottom), shade)
                }
                Result.success(PagePipeline.Lettered(bitmap, came))
            }
        }
        restubDefaultDispatcher()
    }

    // The lines a drawing's lettering finds cramped, and each line's box filled with a grey of its own, far enough from
    // the next to be told on a page kept as a lossy picture
    private var cramped = emptySet<String>()

    // The shorter English each drawing's lines come back with
    private var came = emptyMap<String, String?>()
    private val said = mutableListOf<String>()

    private fun greyOf(line: String): Int {
        if (line !in said) said += line
        return FIRST_GREY + said.indexOf(line) * GREY_STEP
    }

    private fun lineAt(page: ByteArray, row: Int): String? {
        val grey = Color.green(BitmapFactory.decodeByteArray(page, 0, page.size).getPixel(WIDTH / 4, row))
        return said.firstOrNull { abs(greyOf(it) - grey) < GREY_STEP / 2 }
    }

    // Three slices of one strip, each 100 x 500, each decode of a page noted by its index
    private val decoded = mutableListOf<Int>()

    private val seamRecords by lazy { strip().flatMap { part -> part.seams.map { it.record } }.toSet() }

    private fun strip(decision: String = DECISION): List<MangaPart> {
        val images = List(3) { i ->
            val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.WHITE)
                setPixel(0, 0, Color.rgb(i, i, i))
            }
            ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        }
        val slices = List(3) { i ->
            Slice("page $i", WIDTH to HEIGHT) {
                decoded += i
                images[i]
            }
        }
        return List(3) { i ->
            MangaPageTranslator.partOf(
                decision,
                DECISION,
                i,
                slices[i],
                slices.getOrNull(i - 1),
                slices.getOrNull(i + 1),
            )
        }
    }

    @Test
    fun `a strip's seams are read in their pages' batch, one pipeline read, each page decoded once`() = runTest {
        countPipelineCalls()
        val parts = strip()

        val read = translator().read(run, parts, session, gate) {}

        read.all { it is PartRead.Ok } shouldBe true
        assertSoftly {
            reads shouldBe 1
            decoded.sorted() shouldBe listOf(0, 1, 2)
        }
    }

    // The phone's own reader asks no engine, whose gate stops any other reader at its next request
    @Test
    fun `a read on the phone nobody wants any more stops before its next page`() = runTest {
        countPipelineCalls()
        val wanted = SpendGate({ decoded.isEmpty() }, mayPay = { true })

        shouldThrow<Stopped> { translator().read(run, strip(), session, wanted) {} }

        decoded shouldBe listOf(0)
    }

    // The strip's three pages drawn, each with its own line and a bubble across each of its seams, whose reads are kept
    private suspend fun drawStrip(run: MangaPageTranslator.Plan.Run = this.run): List<PartResult> {
        val parts = strip()
        // Each seam's read kept, as the pages' read left it: a band of a width from each page
        parts.flatMap { it.seams }.distinctBy { it.record }.forEach { seam ->
            records[seam.index to seam.record] =
                PageRecord.encode(PageRead(emptyList(), BooleanArray(WIDTH * 2 * WIDTH)), WIDTH, 2 * WIDTH)
        }
        fun region(top: Float, bottom: Float) = PageRegion(PageBox(0.2f, top, 0.8f, bottom), WORD, "", null)
        val pages = parts.map { part ->
            val crossing = part.seams.map { if (it.atFoot) region(0.95f, 1.05f) else region(-0.05f, 0.05f) }
            Answered(
                part,
                PageRead(crossing + region(0.4f, 0.5f), BooleanArray(WIDTH * HEIGHT)),
                PartResult.Whole(mapOf(WORD to "Hello"), "Engine"),
            )
        }
        return translator().draw(run, pages, session, gate, { _, _ -> }, { i, _ -> shownOnly += i }) {}
    }

    @Test
    fun `a strip's seam patches are drawn in their pages' draw, one pipeline draw, each page decoded once`() =
        runTest {
            countPipelineCalls()

            val results = drawStrip()

            results.all { it is PartResult.Whole } shouldBe true
            assertSoftly {
                draws shouldBe 1
                decoded.sorted() shouldBe listOf(0, 1, 2)
            }
        }

    // A page whose read record the folder would not take is not kept: kept, a chapter given Translate again would end
    // its mark with the old record under the key, which the next draw change would draw from
    @Test
    fun `a page whose read record is not stored is shown but not kept, the others are`() = runTest {
        countPipelineCalls()
        refusedRecords += strip()[1].record

        val results = drawStrip()

        results.map { (it as? PartResult.Failed)?.code } shouldBe listOf(null, ErrorCode.STORAGE_FAILED, null)
        shownOnly shouldBe listOf(1)
        (strip()[1].index to strip()[1].key in files) shouldBe false
    }

    // Kept, the page would hold a patch the page across the seam cannot find, and draws again its own way
    @Test
    fun `a seam's patch that is not stored leaves both its pages shown but not kept`() = runTest {
        countPipelineCalls()
        refusedPages += strip()[0].seams.single().key

        val results = drawStrip()

        results.map { (it as? PartResult.Failed)?.code } shouldBe
            listOf(ErrorCode.STORAGE_FAILED, ErrorCode.STORAGE_FAILED, null)
        shownOnly shouldBe listOf(0, 1)
    }

    // Shown over the pages held from before Translate again, since these were read whole
    @Test
    fun `a seam whose reading is not stored leaves both its pages shown but not kept`() = runTest {
        countPipelineCalls()
        val parts = strip()
        refusedRecords += parts[0].seams.single().record
        coEvery { session.wholePage(any(), any(), any(), any(), any(), any()) } returns KeptPage.of(byteArrayOf(1))
        restubDefaultDispatcher()

        val pages = translator().read(run, parts, session, gate) {}.mapIndexed { i, read ->
            val own = PageRegion(PageBox(0.2f, 0.4f, 0.8f, 0.5f), WORD, "", null)
            val ok = (read as PartRead.Ok).read
            val lettered = PageRead(ok.regions + own, ok.core, cutOff = ok.cutOff, bands = ok.bands)
            Answered(parts[i], lettered, PartResult.Whole(mapOf(WORD to "Hello"), "Engine"))
        }
        val results = translator().draw(run, pages, session, gate, { _, _ -> }, { i, _ -> shownOnly += i }) {}

        results.map { (it as? PartResult.Failed)?.code } shouldBe
            listOf(ErrorCode.STORAGE_FAILED, ErrorCode.STORAGE_FAILED, null)
        shownOnly shouldBe listOf(0, 1)
    }

    // Named by what each page and patch holds, so both pages of a seam find the one patch
    @Test
    fun `a strip in another spelling is kept apart from its own, each seam's patch drawn once for both its pages`() =
        runTest {
            countPipelineCalls()
            val _ = drawStrip()
            val own = files.keys.toSet()
            shortens.clear()

            val results =
                drawStrip(
                    run.copy(
                        spellings = NameSpellings(listOf(SpelledName(WORD, setOf("Hello", "Hullo"), "Hullo", "Hello"))),
                    ),
                )

            results.all { it is PartResult.Whole } shouldBe true
            assertSoftly {
                shortens.size shouldBe 5
                (files.keys - own).map { (index, key) -> index to key.substringBeforeLast("-") }.toSet() shouldBe own
            }
        }

    // The strip with a balloon over each seam, kept, or drawn from its records, as [run] and [decision] have it: what
    // each seam's balloon says on the page above it and on the page below
    private suspend fun seamsOf(run: MangaPageTranslator.Plan.Run, decision: String): List<Pair<String?, String?>> {
        val parts = strip(decision)
        val translator = translator()
        val missing = parts.filter { translator.kept(run, it, session) == KeptPage.None }
        val pages = translator.read(run, missing, session, gate) {}.zip(missing) { read, part ->
            Answered(part, (read as PartRead.Ok).read, PartResult.Whole(emptyMap(), "Engine"))
        }
        translator.draw(run, pages, session, gate, { _, _ -> }) {}.all { it is PartResult.Whole } shouldBe true
        val shown = parts.map { checkNotNull(translator.kept(run, it, session).keptBytes()) }
        return listOf(0, 1).map { lineAt(shown[it], HEIGHT - 5) to lineAt(shown[it + 1], 5) }
    }

    @Test
    fun `a balloon over a seam reads alike on both its pages, whatever spelling and font the strip is drawn in`() =
        runTest {
            countPipelineCalls()
            // The first balloon has no room for the longest spelling
            cramped = setOf("Alexandrina is here")
            val answers = mapOf("$WORD 0" to "Reon is here", "$WORD 1" to "Reon!")
            fun balloon(seam: Int, top: Float, bottom: Float) =
                PageRegion(PageBox(0.2f, top, 0.8f, bottom), "$WORD ${-1 - seam}", "", null)
            val parts = strip()
            parts.flatMap { it.seams }.distinctBy { it.record }.forEach { seam ->
                val line = balloon(seam.index, 0.4f, 0.6f).let { it.copy(lettering = answers.getValue(it.original)) }
                val band = PageRead(listOf(line), BooleanArray(WIDTH * 2 * WIDTH))
                records[seam.index to seam.record] = PageRecord.encode(band, WIDTH, 2 * WIDTH)
            }
            val pages = parts.map { part ->
                val over = part.seams.map {
                    if (it.atFoot) balloon(it.index, 0.96f, 1.04f) else balloon(it.index, -0.04f, 0.04f)
                }
                Answered(part, PageRead(over, BooleanArray(WIDTH * HEIGHT)), PartResult.Whole(answers, "Engine"))
            }
            val _ = translator().draw(run, pages, session, gate, { _, _ -> }) {}
            fun ledBy(name: String) =
                run.copy(spellings = NameSpellings(listOf(SpelledName(WORD, setOf("Reon", name), name, "Reon"))))
            fun both(first: String?, second: String?) = listOf(first to first, second to second)

            assertSoftly {
                withClue("alone") { seamsOf(run, DECISION) shouldBe both("Reon is here", "Reon!") }
                withClue("merged") { seamsOf(ledBy("Leon"), DECISION) shouldBe both("Leon is here", "Leon!") }
                withClue("another order, too long") {
                    seamsOf(ledBy("Alexandrina"), DECISION) shouldBe both("Reon is here", "Alexandrina!")
                }
                withClue("another font") {
                    seamsOf(ledBy("Alexandrina"), "font") shouldBe both("Reon is here", "Alexandrina!")
                }
                withClue("unmerged") { seamsOf(run, "font") shouldBe both("Reon is here", "Reon!") }
                reads shouldBe 0
            }
        }

    // The seam's one patch is drawn from whichever page comes first, so neither may hold words the other lacks
    @Test
    fun `shorter English is kept for a page's own lines and not for a balloon over its seam`() = runTest {
        countPipelineCalls()
        came = mapOf("Hello" to "Hi")

        val _ = drawStrip()

        val part = strip().first()
        val kept = PageRecord.decode(records.getValue(part.index to part.record), WIDTH, HEIGHT)!!.regions
        kept.map { Seams.isCrossing(it) to it.shorter } shouldBe listOf(true to null, false to "Hi")
    }

    // A name corrected in the glossary, say: the shorter English was of the words before
    @Test
    fun `a line's shorter English is let go of once its answer is another`() = runTest {
        countPipelineCalls()
        val drawn = mutableListOf<String?>()
        val part = strip().first().let {
            MangaPart(0, it.image, it.key, it.record, it.width, it.height, read = it.read)
        }
        for (answer in listOf("Hello there", "Hullo there")) {
            val line = PageRegion(PageBox(0.2f, 0.4f, 0.8f, 0.5f), WORD, "Hello there", null, shorter = "Hi")
            val page = PageRead(listOf(line), BooleanArray(WIDTH * HEIGHT), recorded = true)
            cramped = setOf(answer)
            val _ = translator().draw(
                run,
                listOf(Answered(part, page, PartResult.Whole(mapOf(WORD to answer), "Engine"))),
                session,
                gate,
                { _, bytes -> drawn += lineAt(bytes, 225) },
            ) {}
        }

        drawn shouldBe listOf("Hi", "Hullo there")
    }

    // A patch letters its crossing English as answered, as it did drawn on its own: a shorter ask refused for it
    // would fail both its pages
    @Test
    fun `a strip's seam patches are drawn with no line asked shorter, their pages' own lines are`() = runTest {
        countPipelineCalls()

        val _ = drawStrip()

        shortens shouldBe listOf(true, true, true, false, false)
    }

    // Its band's first reading letters both its pages, and neither it nor its patch is kept, or the pages read whole
    // later would lay it
    @Test
    fun `a strip whose seam was cut off is drawn unfinished and keeps nothing of the seam`() = runTest {
        countPipelineCalls()
        cutsBands = true
        val unfinished = mutableListOf<Int>()
        coEvery { session.wholePage(any(), any(), any(), any(), any(), any()) } returns KeptPage.None
        coEvery { session.writeUnfinishedPage(any(), any(), any(), any(), any(), any(), any()) } returns PageWrite.KEPT
        restubDefaultDispatcher()
        val parts = strip()

        val pages = translator().read(run, parts, session, gate) {}.mapIndexed { i, read ->
            Answered(parts[i], (read as PartRead.Ok).read, PartResult.Whole(mapOf(WORD to "Hello"), "Engine"))
        }
        val results = translator().draw(run, pages, session, gate, { _, _ -> }, { i, _ -> unfinished += i }) {}

        results shouldBe List(3) { PartResult.Failed(ErrorCode.NETWORK_ERROR) }
        unfinished shouldBe listOf(0, 1, 2)
        (records.size to files.size) shouldBe (0 to 0)
        shortens.distinct() shouldBe listOf(false)
    }

    // A cleaned page's names are respelled as it is read
    @Test
    fun `a cleaned strip whose seam was cut off is cut off too`() = runTest {
        countPipelineCalls()
        cutsBands = true

        val read = translator().read(run.copy(mode = PageMode.OVERLAID), strip(), session, gate) {}

        read.map { (it as PartRead.Ok).read.cutOff?.code } shouldBe List(3) { ErrorCode.NETWORK_ERROR }
    }

    // A record would say the band holds no such text, and Retry would never ask
    @Test
    fun `a seam holding text nothing could read is given to its pages and kept no record of`() = runTest {
        countPipelineCalls()
        unreadBands = true

        val read = translator().read(run, strip(), session, gate) {}

        read.map { (it as PartRead.Ok).read.regions.any(PageRegion::unread) } shouldBe List(3) { true }
        records.keys.map { it.second }.filter { it in seamRecords } shouldBe emptyList()
    }

    // Nothing on it is drawn, so no patch is made of it, and it holds neither page back
    @Test
    fun `a seam holding only an empty spot is kept and leaves both its pages whole`() = runTest {
        countPipelineCalls()
        emptyBands = true
        ownRegions = listOf(PageRegion(PageBox(0.2f, 0.4f, 0.8f, 0.5f), WORD, "Hello", null))
        val parts = strip()

        val pages = translator().read(run, parts, session, gate) {}.mapIndexed { i, read ->
            Answered(parts[i], (read as PartRead.Ok).read, PartResult.Whole(emptyMap(), "Engine"))
        }
        val results = translator().draw(run, pages, session, gate, { _, _ -> }, { _, _ -> }) {}

        results.map { it is PartResult.Whole } shouldBe List(3) { true }
        shortens.size shouldBe 3
        seamRecords.all { seam -> records.keys.any { it.second == seam } } shouldBe true
        // Each on the page above it
        parts.map { PageMarks.spotsOn(files.getValue(it.index to it.key)) } shouldBe listOf(1, 1, 0)
    }

    @Test
    fun `an empty spot across a seam is counted on the page above though nothing on it is lettered`() = runTest {
        countPipelineCalls()
        emptyBands = true
        val parts = strip()

        val pages = translator().read(run, parts, session, gate) {}.mapIndexed { i, read ->
            Answered(parts[i], (read as PartRead.Ok).read, PartResult.Whole(emptyMap(), "Engine"))
        }
        val _ = translator().draw(run, pages, session, gate, { _, _ -> }, { _, _ -> }) {}

        draws shouldBe 0
        parts.map { PageMarks.spotsOn(files.getValue(it.index to it.key)) } shouldBe listOf(1, 1, 0)
    }

    // The regions of each page of a strip whose seams were read "Hello" before Translate again, its mask marked in full
    private suspend fun readOverSeam(spot: Boolean): List<List<PageRegion>> {
        countPipelineCalls()
        emptyBands = spot
        val parts = strip()
        val across = PageRegion(PageBox(0.25f, 0.4f, 0.75f, 0.6f), WORD, "Hello", null, kind = RegionKind.SPEECH)
        coEvery { session.heldRecord(any(), any(), any(), any(), any()) } answers {
            val seam = parts.flatMap { it.seams }.firstOrNull { it.record == arg(3) }
            if (seam == null) return@answers KeptPage.None
            val height = MangaPageTranslator.bandOf(parts.first { seam in it.seams }, seam).second
            KeptPage.of(
                PageRecord.encode(
                    PageRead(
                        listOf(across),
                        BooleanArray(WIDTH * height) {
                            true
                        },
                    ),
                    WIDTH,
                    height,
                ),
            )
        }

        val read = translator().read(run, parts, session, gate) {}.map { (it as PartRead.Ok).read }

        records.filterKeys { it.second in seamRecords }.size shouldBe 2
        return read.map { it.regions }
    }

    @Test
    fun `an empty spot across a seam takes the line its band held there, a half on each page`() = runTest {
        val read = readOverSeam(spot = true)

        read.map { page -> page.map { it.lettering to it.kind } } shouldBe
            listOf(1, 2, 1).map { n -> List(n) { "Hello" to RegionKind.SPEECH } }
        read.map { page -> page.map { Seams.isAt(it, atFoot = true) } } shouldBe
            listOf(listOf(true), listOf(false, true), listOf(false))
        // What the erase needs of it, inside its box alone
        val kept = PageRecord.decode(records.entries.first { it.key.second in seamRecords }.value, WIDTH, 2 * WIDTH)!!
        val box = PageBox(0.25f, 0.4f, 0.75f, 0.6f).inPixels(WIDTH, 2 * WIDTH)
        kept.core.count { it } shouldBe box.area
    }

    @Test
    fun `an empty spot across a seam takes no line its band letters elsewhere in that place`() = runTest {
        besideSpot = listOf(0.4f to 0.49f, 0.51f to 0.6f).map { (top, bottom) ->
            PageRegion(PageBox(0.25f, top, 0.75f, bottom), WORD, "New", null)
        }

        readOverSeam(spot = true).flatten().map { it.lettering to it.foundEmpty } shouldBe List(4) { "" to true }
    }

    // The band calls the bubble empty where a page read a half of it alone: two lines in one bubble otherwise
    @Test
    fun `an empty spot across a seam takes no line that meets one a page letters at its edge`() = runTest {
        suspend fun beside(top: Float, bottom: Float, english: String): List<List<String>> {
            records.clear()
            ownRegions = listOf(PageRegion(PageBox(0.25f, top, 0.75f, bottom), WORD, english, null))
            return readOverSeam(spot = true).map { page -> page.map { it.lettering } }
        }
        for ((top, bottom) in listOf(0.9f to 0.97f, 0.03f to 0.1f)) {
            beside(top, bottom, "Half") shouldBe
                listOf(listOf("Half", ""), listOf("Half", "", ""), listOf("Half", ""))
        }

        // Off the edge it is no half of the line
        beside(0.8f, 0.9f, "Own") shouldBe
            listOf(listOf("Own", "Hello"), listOf("Own", "Hello", "Hello"), listOf("Own", "Hello"))
        // With no English it is dropped for the line, on each page with a seam at its foot
        beside(0.9f, 0.97f, "") shouldBe listOf(listOf("Hello"), listOf("Hello", "Hello"), listOf("", "Hello"))
    }

    // A line its seam's new one stands in for is drawn by neither, and would leave the menu's count with the spot
    @Test
    fun `a page's spot takes no old line its seam's new one would keep from the draw`() = runTest {
        countPipelineCalls()
        val part = strip().first()
        fun region(top: Float, bottom: Float, english: String, empty: Boolean = false) =
            PageRegion(PageBox(0.2f, top, 0.8f, bottom), WORD, english, null, foundEmpty = empty)
        val seam = part.seams.single()
        records[seam.index to seam.record] = PageRecord.encode(
            PageRead(listOf(region(0.45f, 0.6f, "New across")), BooleanArray(WIDTH * 2 * WIDTH)),
            WIDTH,
            2 * WIDTH,
        )
        restubDefaultDispatcher()
        for ((foot, spots) in listOf(0.99f to 1, 0.97f to 0)) {
            val old = PageRead(listOf(region(0.9f, foot, "Old")), BooleanArray(WIDTH * HEIGHT))
            coEvery { session.heldRecord(any(), any(), any(), any(), any()) } returns
                KeptPage.of(PageRecord.encode(old, WIDTH, HEIGHT))
            val read = listOf(region(0.98f, 1.04f, "New across"), region(0.9f, 0.97f, "", empty = true))
            val page = Answered(
                part,
                PageRead(read, BooleanArray(WIDTH * HEIGHT)),
                PartResult.Whole(emptyMap(), "Engine"),
            )

            val _ = translator().draw(run, listOf(page), session, gate, { _, _ -> }, { _, _ -> }) {}

            PageMarks.spotsOn(files.getValue(part.index to part.key)) shouldBe spots
        }
    }

    @Test
    fun `a band read anew as holding no text loses the line it held`() = runTest {
        readOverSeam(spot = false) shouldBe List(3) { emptyList() }
    }

    // Kept as its old picture, the page above would show half of the old line beside half of the new one
    @Test
    fun `a page whose spot takes an old line letters its seam as the page below does`() = runTest {
        countPipelineCalls()
        val parts = strip()
        fun region(top: Float, bottom: Float, english: String, empty: Boolean = false) =
            PageRegion(PageBox(0.2f, top, 0.8f, bottom), WORD, english, null, foundEmpty = empty)
        parts.flatMap { it.seams }.distinctBy { it.record }.forEach { seam ->
            records[seam.index to seam.record] = PageRecord.encode(
                PageRead(listOf(region(0.4f, 0.6f, "New across")), BooleanArray(WIDTH * 2 * WIDTH)),
                WIDTH,
                2 * WIDTH,
            )
        }
        val old = listOf(region(0.1f, 0.2f, "A"), region(0.3f, 0.4f, "B"), region(0.95f, 1.05f, "Old across"))
        coEvery { session.wholePage(any(), any(), any(), any(), any(), any()) } returns
            KeptPage.of(byteArrayOf(1, 2, 3))
        coEvery { session.heldRecord(any(), any(), any(), any(), any()) } returns
            KeptPage.of(PageRecord.encode(PageRead(old, BooleanArray(WIDTH * HEIGHT)), WIDTH, HEIGHT))
        restubDefaultDispatcher()
        val pages = parts.mapIndexed { i, part ->
            val crossing = part.seams.map {
                if (it.atFoot) region(0.95f, 1.05f, "New across") else region(-0.05f, 0.05f, "New across")
            }
            val own = if (i == 0) region(0.3f, 0.4f, "", empty = true) else region(0.3f, 0.4f, "Own")
            val read = PageRead(crossing + own, BooleanArray(WIDTH * HEIGHT))
            Answered(part, read, PartResult.Whole(emptyMap(), "Engine"))
        }

        val results = translator().draw(run, pages, session, gate, { _, _ -> }, { _, _ -> }) {}

        results.all { it is PartResult.Whole } shouldBe true
        parts.map { p ->
            PageRecord.decode(records.getValue(p.index to p.record), WIDTH, HEIGHT)!!.regions.map { it.lettering }
        } shouldBe listOf(
            listOf("New across", "B"),
            listOf("New across", "New across", "Own"),
            listOf("New across", "Own"),
        )
        files.getValue(0 to parts[0].key).size shouldBeGreaterThan 3
    }

    // What each page read of its own is shown, its half of the text the cut went through too; the seam is asked again
    private suspend fun shownBesideUnreadSeams(failure: Exception, ends: PartResult) {
        countPipelineCalls()
        failsBand = 1
        bandFailure = failure
        fun own(top: Float, bottom: Float) = PageRegion(PageBox(0.2f, top, 0.8f, bottom), WORD, "", null)
        ownRegions = listOf(own(0.4f, 0.5f), own(0.9f, 0.97f), own(0.95f, 1f))
        val unfinished = mutableListOf<Int>()
        coEvery { session.wholePage(any(), any(), any(), any(), any(), any()) } returns KeptPage.None
        coEvery { session.writeUnfinishedPage(any(), any(), any(), any(), any(), any(), any()) } returns PageWrite.KEPT
        restubDefaultDispatcher()
        val parts = strip()

        val pages = translator().read(run, parts, session, gate) {}.mapIndexed { i, read ->
            Answered(parts[i], (read as PartRead.Ok).read, PartResult.Whole(mapOf(WORD to "Hello"), "Engine"))
        }
        val results = translator().draw(run, pages, session, gate, { _, _ -> }, { i, _ -> unfinished += i }) {}

        assertSoftly {
            pages.map { page -> page.read.regions.filterNot { it.unread }.map { it.box.bottom } } shouldBe
                List(3) { listOf(0.5f, 0.97f, 1f) }
            pages.map { page -> page.read.regions.count { it.unread } } shouldBe listOf(1, 2, 1)
            results.map { if (it is PartResult.Partial) it.copy(answers = emptyMap()) else it } shouldBe
                List(3) { ends }
            unfinished shouldBe listOf(0, 1, 2)
            // The pages alone, as nothing on their seams is drawn
            shortens.size shouldBe 3
            (records.size to files.size) shouldBe (0 to 0)
        }
    }

    @Test
    fun `a strip whose seams could not be read is shown with each page's own text`() = runTest {
        shownBesideUnreadSeams(IllegalStateException("unread"), PartResult.Partial(emptyMap(), Reason.INCOMPLETE))
    }

    @Test
    fun `a strip whose seams a failure cut off is shown, and says why`() = runTest {
        val offline = TranslationFailure("offline", ErrorCode.NETWORK_ERROR)
        shownBesideUnreadSeams(offline, PartResult.Failed(ErrorCode.NETWORK_ERROR))
    }

    // The reader and the queue reading two pages of one strip at once: the seam between them is read by one of them
    // and taken by the other, whichever comes to it first, so a paid engine is asked for its band once
    @Test
    fun `a seam band two runs reach at once is read once`() = runTest {
        countPipelineCalls()
        val firstRead = hold(1)
        val parts = strip()
        val translator = translator()

        val reads = listOf(listOf(parts[0]), listOf(parts[1])).map { batch ->
            async { translator.read(run, batch, session, gate) {} }
        }
        advanceUntilIdle()
        firstRead.complete(Unit)

        reads.awaitAll().flatten().all { it is PartRead.Ok } shouldBe true
        bandReads shouldBe 2
    }

    // A run that found no record, then lost the race to one that read and kept the band before it could claim it
    @Test
    fun `a band kept between the look for its record and the claim is taken, not read again`() = runTest {
        countPipelineCalls()
        val look = CompletableDeferred<Unit>()
        seamLook = look
        val parts = strip()
        val translator = translator()
        val late = async { translator.read(run, listOf(parts[0]), session, gate) {} }
        advanceUntilIdle()

        val first = async { translator.read(run, listOf(parts[0]), session, gate) {} }
        advanceUntilIdle()
        look.complete(Unit)

        listOf(first, late).awaitAll().flatten().all { it is PartRead.Ok } shouldBe true
        bandReads shouldBe 1
    }

    // The run holding a strip's two seams keeps the one the other run waits for, then is slow keeping its second
    @Test
    fun `a run waiting on a band another run reads waits only until that band is kept`() = runTest {
        countPipelineCalls()
        val firstRead = hold(1)
        val parts = strip()
        slowKeep = parts[1].seams.single { it.atFoot }.record
        val translator = translator()
        val claimer = async { translator.read(run, listOf(parts[1]), session, gate) {} }
        val waiter = async { translator.read(run, listOf(parts[0]), session, gate) {} }
        advanceUntilIdle()

        firstRead.complete(Unit)
        advanceUntilIdle()

        assertSoftly {
            waiter.isCompleted shouldBe true
            claimer.isCompleted shouldBe false
        }
        keeping.complete(Unit)
        claimer.await()
    }

    // The band's claimer reads it and keeps nothing, so the run waiting on it reads it after all, its page read; the
    // run's other band, below, is its own and read either way
    @Test
    fun `a band left unkept by its claimer is read again for a page of this run that was read`() = runTest {
        bandReads(ownFailed = false) shouldBe 3
    }

    @Test
    fun `a band left unkept by its claimer is not read again when this run's own page failed`() = runTest {
        bandReads(ownFailed = true) shouldBe 2
    }

    private suspend fun TestScope.bandReads(ownFailed: Boolean): Int {
        countPipelineCalls()
        val firstRead = hold(1)
        failsBand = 1
        if (ownFailed) failsPage += 1
        val parts = strip()
        val translator = translator()
        val claimer = async { translator.read(run, listOf(parts[0]), session, gate) {} }
        val waiter = async { translator.read(run, listOf(parts[1]), session, gate) {} }
        advanceUntilIdle()

        firstRead.complete(Unit)
        awaitAll(claimer, waiter)
        return bandReads
    }

    // A draw waits for every read due on the phone, so a band read again and then stopped must still let it go
    @Test
    fun `a band read again and stopped before its step lets the phone go to draws`() = runTest {
        countPipelineCalls()
        val firstRead = hold(1)
        failsBand = 1
        stalls = 3
        val parts = strip()
        val translator = translator()
        val claimer = async { translator.read(run, listOf(parts[0]), session, gate) {} }
        val waiter = async { translator.read(run, listOf(parts[1]), session, gate) {} }
        advanceUntilIdle()
        firstRead.complete(Unit)
        claimer.await()
        advanceUntilIdle()
        waiter.cancel()
        advanceUntilIdle()

        val phone = MangaPageTranslator::class.java.getDeclaredField("phone").apply { isAccessible = true }
            .get(translator) as PhoneLock
        val draw = async { phone.draw(HeapShares(Long.MAX_VALUE), 0L) {} }
        advanceUntilIdle()

        draw.isCompleted shouldBe true
    }

    // A band read again has no page of its batch decoded, so its own page is decoded to cut it beside the other's
    @Test
    fun `a band read again holds its share of the heap for both pages it is cut from`() = runTest {
        val _ = bandReads(ownFailed = false)
        val part = strip()[1]
        val seam = part.seams.single { !it.atFoot }

        pixels[3] shouldBe listOf(WIDTH.toLong() * MangaPageTranslator.bandOf(part, seam).second + 2L * WIDTH * HEIGHT)
    }

    // Two runs left waiting on a band whose claimer kept none both read it again: one claims it, the other takes it
    @Test
    fun `a band two waiting runs read again is read once`() = runTest {
        countPipelineCalls()
        val firstRead = hold(1)
        val retake = hold(4)
        failsBand = 1
        val parts = strip()
        val translator = translator()
        val claimer = async { translator.read(run, listOf(parts[0]), session, gate) {} }
        val waiters = List(2) { async { translator.read(run, listOf(parts[1]), session, gate) {} } }
        advanceUntilIdle()

        firstRead.complete(Unit)
        advanceUntilIdle()
        retake.complete(Unit)
        val _ = awaitAll(claimer, *waiters.toTypedArray())

        bandReads shouldBe 3
    }

    private fun white(width: Int, height: Int) = Raster(width, height, IntArray(width * height) { Color.WHITE })

    private companion object {
        const val WORD = "ことば"
        const val DECISION = "decision"
        const val WIDTH = 100
        const val HEIGHT = 500
        const val FIRST_GREY = 20
        const val GREY_STEP = 35
    }
}
