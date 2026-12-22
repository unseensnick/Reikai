@file:OptIn(EngineTransport::class)

package reikai.translate.page

import io.kotest.matchers.shouldBe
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
            override suspend fun get(keys: Collection<String>, chapter: CachedChapter) = get(keys)
            override suspend fun put(entries: Map<String, String>, chapter: CachedChapter?) = rows.putAll(entries)
            override suspend fun forget(
                keys: Collection<String>,
                chapters: Collection<CachedChapter>,
                series: Collection<Pair<StoredType, Long>>,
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
            return left.removeFirst() ?: throw TranslationFailure("cut off", TranslationResult.ErrorCode.BAD_ANSWER)
        }
    }

    private val page = Raster(200, 200, IntArray(200 * 200) { -1 })
    private val found = Detection(BooleanArray(200 * 200), listOf(Box(60, 60, 140, 80)), emptyList())

    private suspend fun read(engine: ReadsImages) = LedPageReader(
        GatedImages(
            engine,
            SpendGate({
                true
            }) { true },
            ImageAnswers(storage.session(), IMAGE_CHAPTER, Long.MAX_VALUE, "reader", null, PaidRequests(), {
                true
            }) { true },
        ),
        checks = false,
    ).read(page, found).read.regions.map { it.original }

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

    // A block no reply came back for at all would leave its bubble unlettered on a page kept as done
    @Test
    fun `a block no reply came back for twice fails the page, and Retry asks it again`() = runTest {
        val engine = Turns(null, null, "お前")

        val first = runCatching { read(engine) }
        val retry = read(engine)

        (first.exceptionOrNull() as? TranslationFailure)?.code shouldBe TranslationResult.ErrorCode.BAD_ANSWER
        retry shouldBe listOf("お前")
    }
}
