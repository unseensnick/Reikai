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
import reikai.translate.engine.TranslationResult
import reikai.translate.page.free.Detection
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster

// Under Robolectric, whose Bitmap crops and encodes the blocks as the phone does
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LedPageReaderTest {

    private val rows = mutableMapOf<String, String>()
    private val storage = TranslationStorage(
        object : TranslationCacheRepository {
            override suspend fun get(keys: Collection<String>) = rows.filterKeys { it in keys }
            override suspend fun put(entries: Map<String, String>, chapter: CachedChapter?) = rows.putAll(entries)
            override suspend fun forget(
                keys: Collection<String>,
                chapters: Collection<CachedChapter>,
            ) = Unit
            override suspend fun clear() = rows.clear()
        },
        mockk(relaxed = true),
        NoPendingCarries,
    )

    // Answers each crop in turn; a null answer is one cut off at its length cap, which reads as no reply at all
    private class Turns(vararg answers: String?) : ReadsImages {
        override val boxes = BoxStyle.PIXELS
        private val left = ArrayDeque(answers.toList())
        var asked = 0

        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String {
            asked++
            return left.removeFirst() ?: throw TranslationFailure("cut off", TranslationResult.ErrorCode.CUT_OFF)
        }
    }

    private val page = Raster(200, 200, IntArray(200 * 200) { -1 })
    private val found = Detection(BooleanArray(200 * 200), listOf(Box(60, 60, 140, 80)), emptyList())

    private suspend fun read(engine: ReadsImages) = reader(engine, checks = false)
        .read(page, found).read.regions.map { it.original }

    private fun reader(engine: ReadsImages, checks: Boolean) = LedPageReader(
        GatedImages(
            engine,
            SpendGate({
                true
            }) { true },
            ImageAnswers(storage.session(), IMAGE_CHAPTER, "en", Long.MAX_VALUE, "reader", null, PaidRequests(), {
                true
            }) { true },
        ),
        checks = checks,
    )

    @Test
    fun `a doubted block the network cuts off keeps its first text on a page cut off`() = runTest {
        val offline = TranslationFailure("offline", TranslationResult.ErrorCode.NETWORK_ERROR)
        val engine = object : ReadsImages {
            override val boxes = BoxStyle.PIXELS

            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String) =
                if (prompt == LedPageReader.PROMPT) "お前" else throw offline
        }
        val check = mockk<ReadingCheck> { every { vote(any(), any(), any(), any(), any()) } returns Vote({ 1 }) }

        val checking = reader(engine, checks = true).read(page, found)
        checking.vote(page) { check }
        val read = checking.checked(page)

        read.regions.map { it.original } shouldBe listOf("お前")
        read.cutOff?.code shouldBe TranslationResult.ErrorCode.NETWORK_ERROR
    }

    // Invented text goes only where the phone heard none of it and the engine's second look reads nothing, off any bubble
    @Test
    fun `a block neither the phone nor a second look finds text in goes, unless it is in a bubble`() = runTest {
        suspend fun checked(unheard: Boolean, bubbles: List<Box>, second: String, doubted: Int = 0): List<String> {
            rows.clear()
            val check = mockk<ReadingCheck> {
                every { vote(any(), any(), any(), any(), any()) } returns Vote({ doubted }, unheard)
            }
            val checking = reader(Turns("お前", second), checks = true)
                .read(page, Detection(found.core, found.lines, bubbles))
            checking.vote(page) { check }
            return checking.checked(page).regions.map { it.original }
        }
        val bubble = listOf(Box(40, 40, 160, 100))

        checked(unheard = true, emptyList(), "") shouldBe emptyList()
        checked(unheard = true, emptyList(), "I cannot read this") shouldBe listOf("お前")
        checked(unheard = false, emptyList(), "", doubted = 1) shouldBe listOf("お前")
        checked(unheard = true, bubble, "") shouldBe listOf("お前")
    }

    // The prompt asks for nothing where the box holds no text, so a refusal is off its spec: not kept, asked again at once
    @Test
    fun `a block's reply that is neither text nor nothing is asked again in the run`() = runTest {
        val engine = Turns("I cannot read this image", "お前")

        val read = read(engine)

        read shouldBe listOf("お前")
        engine.asked shouldBe 2
    }

    // English lettering, or a drawing, the detector took for text is read twice as no original: the block is dropped and
    // the page drawn, never failed, or every Retry would pay for the crop again
    @Test
    fun `a block read twice as no original script is dropped, and the page drawn`() = runTest {
        val engine = Turns("BANG!", "BANG!")

        val read = read(engine)

        read shouldBe emptyList()
        engine.asked shouldBe 2
    }

    // A scream drawn as long vowel marks is lettering in the original though no script's, as the page read keeps it
    @Test
    fun `a block read as long vowel marks is kept on the first reply`() = runTest {
        val engine = Turns("ーー!")

        val read = read(engine)

        read shouldBe listOf("ーー!")
        engine.asked shouldBe 1
    }

    // Kept as done, the page would leave the block's bubble as drawn for good; failed, it would hide the other's text
    @Test
    fun `a block no reply came back for twice is left unanswered beside the other's text, and Retry asks it alone`() =
        runTest {
            val two = Detection(found.core, found.lines + Box(60, 160, 140, 180), emptyList())
            page.argb[60 * 200 + 60] = 0
            val engine = Turns("お前", null, null, "だれ")
            suspend fun read() = reader(engine, checks = false).read(page, two).read

            val first = read()
            val retry = read()

            first.regions.map { it.original to it.unread } shouldBe listOf("お前" to false, "" to true)
            first.refused?.code shouldBe TranslationResult.ErrorCode.BAD_ANSWER
            retry.regions.map { it.original to it.unread } shouldBe listOf("お前" to false, "だれ" to false)
            engine.asked shouldBe 4
        }

    // One the engine's own parser cannot read
    @Test
    fun `a block answered malformed twice is left unanswered beside the other's text`() = runTest {
        val two = Detection(found.core, found.lines + Box(60, 160, 140, 180), emptyList())
        page.argb[60 * 200 + 60] = 0
        var asked = 0
        val engine = object : ReadsImages {
            override val boxes = BoxStyle.PIXELS

            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String) =
                if (asked++ == 0) "お前" else throw IllegalArgumentException("No message in the answer")
        }

        val read = reader(engine, checks = false).read(page, two).read

        read.regions.map { it.original to it.unread } shouldBe listOf("お前" to false, "" to true)
        read.refused?.code shouldBe TranslationResult.ErrorCode.BAD_ANSWER
        asked shouldBe 3
    }

    // A limit or a refused key meets every later block too
    @Test
    fun `a block that meets a limit fails the page`() = runTest {
        val engine = object : ReadsImages {
            override val boxes = BoxStyle.PIXELS

            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String) =
                throw TranslationFailure("limit", TranslationResult.ErrorCode.RATE_LIMITED)
        }

        runCatching { read(engine) }.exceptionOrNull().let { (it as? TranslationFailure)?.code } shouldBe
            TranslationResult.ErrorCode.RATE_LIMITED
    }
}
