package reikai.translate.page

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import reikai.domain.entry.EntryId
import reikai.translate.Answered
import reikai.translate.ChapterJobSpec
import reikai.translate.KeptPage
import reikai.translate.PageWrite
import reikai.translate.PartRead
import reikai.translate.PartResult
import reikai.translate.SpendGate
import reikai.translate.TranslatedChapter
import reikai.translate.TranslationStorage
import reikai.translate.engine.BoxStyle
import reikai.translate.engine.ReadsImages
import reikai.translate.page.free.Detection
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.letter.LetterPainter
import reikai.translate.page.model.PageModel
import java.io.ByteArrayOutputStream
import java.io.File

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

    @Before
    fun setUp() {
        mockkObject(ReadingCheck.Companion)
        every { ReadingCheck.opened(any(), any()) } answers {
            checkOpens++
            mockk { every { vote(any(), any(), any(), any(), any()) } returns { 0 } }
        }
        mockkObject(LetterPainter.Companion)
        every { LetterPainter.bundled(any()) } returns LetterPainter(Typeface.DEFAULT)
        every { LetterPainter.bundledDrawn(any()) } returns LetterPainter(Typeface.DEFAULT)
    }

    @After
    fun tearDown() {
        unmockkAll()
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
        val reader = LedPageReader(engine, checks = true)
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
        coEvery { readRecord(any(), any(), any(), any()) } answers {
            records[arg<Int>(2) to arg<String>(3)]?.let(KeptPage::Bytes) ?: KeptPage.None
        }
        coEvery { writeRecord(any(), any(), any(), any(), any(), any()) } answers {
            records[arg<Int>(2) to arg<String>(3)] = arg(5)
            PageWrite.KEPT
        }
        coEvery { readPage(any(), any(), any(), any()) } answers {
            files[arg<Int>(2) to arg<String>(3)]?.let(KeptPage::Bytes) ?: KeptPage.None
        }
        coEvery { writePage(any(), any(), any(), any(), any(), any()) } answers {
            files[arg<Int>(2) to arg<String>(3)] = arg(5)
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
        ChapterJobSpec(chapter, emptyList(), mockk(relaxed = true), "engine", "ja", "en", "1"),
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
    )

    // The pipeline MangaPageTranslator builds, each call counted: a read finds no text, a draw marks one pixel
    private fun countPipelineCalls() {
        mockkConstructor(PagePipeline::class)
        coEvery { anyConstructed<PagePipeline>().readOnPhone(any(), any(), any(), any(), any(), any()) } coAnswers {
            reads++
            val page = arg<suspend (Int) -> Raster>(3)
            arg<PhoneLock.Due>(4).done()
            List(arg<Int>(1)) { i ->
                val raster = page(i)
                Result.success(PageRead(emptyList(), BooleanArray(raster.width * raster.height)))
            }
        }
        coEvery { anyConstructed<PagePipeline>().draw(any(), any(), any(), any()) } coAnswers {
            draws++
            arg<List<PagePipeline.Drawing>>(1).map { drawing ->
                val raster = drawing.raster()
                val bitmap = Bitmap.createBitmap(raster.width, raster.height, Bitmap.Config.ARGB_8888)
                bitmap.setPixels(raster.argb, 0, raster.width, 0, 0, raster.width, raster.height)
                bitmap.setPixel(raster.width / 2, raster.height / 2, Color.RED)
                Result.success(bitmap)
            }
        }
    }

    // Three slices of one strip, each 100 x 500, each decode of a page noted by its index
    private val decoded = mutableListOf<Int>()

    private fun strip(): List<MangaPart> {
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
                DECISION,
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

    @Test
    fun `a strip's seam patches are drawn in their pages' draw, one pipeline draw, each page decoded once`() =
        runTest {
            countPipelineCalls()
            val parts = strip()
            // Each seam's read kept, as the pages' read left it: a band of a width from each page
            parts.flatMap { it.seams }.distinctBy { it.record }.forEach { seam ->
                records[seam.index to seam.record] =
                    PageRecord.encode(PageRead(emptyList(), BooleanArray(WIDTH * 2 * WIDTH)), WIDTH, 2 * WIDTH)
            }
            // Each page's own line, and a bubble across each of its seams
            fun region(top: Float, bottom: Float) = PageRegion(PageBox(0.2f, top, 0.8f, bottom), WORD, "", null)
            val pages = parts.map { part ->
                val crossing = part.seams.map { if (it.atFoot) region(0.95f, 1.05f) else region(-0.05f, 0.05f) }
                Answered(
                    part,
                    PageRead(crossing + region(0.4f, 0.5f), BooleanArray(WIDTH * HEIGHT)),
                    PartResult.Whole(mapOf(WORD to "Hello"), "Engine"),
                )
            }

            val results = translator().draw(run, pages, session, gate, { _, _ -> }) {}

            results.all { it is PartResult.Whole } shouldBe true
            assertSoftly {
                draws shouldBe 1
                decoded.sorted() shouldBe listOf(0, 1, 2)
            }
        }

    private fun white(width: Int, height: Int) = Raster(width, height, IntArray(width * height) { Color.WHITE })

    private companion object {
        const val WORD = "ことば"
        const val DECISION = "decision"
        const val WIDTH = 100
        const val HEIGHT = 500
    }
}
