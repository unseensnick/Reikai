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

    private fun reader(engine: ReadsImages, checks: Boolean, charges: Boolean = false) = LedPageReader(
        GatedImages(
            engine,
            SpendGate({
                true
            }) { true },
            ImageAnswers(storage.session(), IMAGE_CHAPTER, "en", Long.MAX_VALUE, "reader", null, PaidRequests(), {
                true
            }) { !charges },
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

    // Its question never says to answer nothing where there is no text, so an empty reply is no word that there is none
    @Test
    fun `a block's text stays after an empty second look, one asked only where a character is doubted`() = runTest {
        suspend fun checked(vote: Vote): Pair<List<String>, Int> {
            rows.clear()
            val engine = Turns("お前", "")
            val check = mockk<ReadingCheck> { every { vote(any(), any(), any(), any(), any()) } returns vote }
            val checking = reader(engine, checks = true).read(page, found)
            checking.vote(page) { check }
            return checking.checked(page).regions.map { it.original } to engine.asked
        }

        checked(Vote({ 1 }, isUnheard = true)) shouldBe (listOf("お前") to 2)
        checked(Vote({ 0 }, isUnheard = true)) shouldBe (listOf("お前") to 1)
    }

    // The prompt asks for nothing where the box holds no text, so a refusal is off its spec: not kept, asked again at once
    @Test
    fun `a block's reply that is neither text nor nothing is asked again in the run`() = runTest {
        val engine = Turns("I cannot read this image", "お前")

        val read = read(engine)

        read shouldBe listOf("お前")
        engine.asked shouldBe 2
    }

    // English lettering, or a drawing, the detector took for text is read twice as no original: the page is drawn, never
    // failed. The reply can also be a refusal of a real line, so the spot is told of, where one read as no text is not
    @Test
    fun `a block read twice as no original script is a spot left as drawn`() = runTest {
        val engine = Turns("BANG!", "BANG!")

        val regions = reader(engine, checks = false).read(page, found).read.regions

        regions.map { it.foundEmpty to it.unread } shouldBe listOf(true to false)
        engine.asked shouldBe 2
    }

    // Marks and digits alone are read right, with nothing to translate, and would bury the refusals the count is for
    @Test
    fun `a block read as no text, or as marks alone, is no spot`() = runTest {
        // A box of its own size each, or the first reply would be kept and answer them all
        val regions = listOf("", "！？", "……", "!! 12", "♡").mapIndexed { i, reply ->
            val block = Detection(found.core, listOf(Box(60, 60, 100 + 10 * i, 80)), emptyList())
            reader(Turns(reply, reply), checks = false).read(page, block).read.regions
        }

        regions shouldBe List(5) { emptyList() }
    }

    @Test
    fun `a spot is of the kind its place on the page gives it`() = runTest {
        val inBubble = Detection(found.core, found.lines, listOf(Box(50, 50, 150, 90)))

        val kinds = listOf(found, inBubble).map {
            reader(Turns("BANG!", "BANG!"), checks = false).read(page, it).read.regions.single().kind
        }

        kinds shouldBe listOf(RegionKind.SFX, RegionKind.SPEECH)
    }

    // Beside a block left unanswered, whose page Retry reads again: not kept, each Retry would pay for the reply again
    private suspend fun askedOnRetry(charges: Boolean, vararg answers: String?): Pair<Int, List<String>> {
        val two = Detection(found.core, found.lines + Box(60, 160, 140, 180), emptyList())
        page.argb[60 * 200 + 60] = 0
        val engine = Turns(*answers, "だれ")
        suspend fun read() = reader(engine, checks = false, charges).read(page, two).read.regions
        read().count { it.unread } shouldBe 1
        val asked = engine.asked
        val texts = read().map { it.original }.filter { it.isNotEmpty() }
        return (engine.asked - asked) to texts
    }

    @Test
    fun `a block a charging engine answered in Latin letters is not asked again on Retry`() = runTest {
        askedOnRetry(charges = true, "BANG!", null) shouldBe (1 to listOf("だれ"))
    }

    @Test
    fun `a block a free engine answered in Latin letters twice is not asked again on Retry`() = runTest {
        askedOnRetry(charges = false, "BANG!", "BANG!", null, null) shouldBe (1 to listOf("だれ"))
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
            first.refused?.code shouldBe TranslationResult.ErrorCode.CUT_OFF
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
