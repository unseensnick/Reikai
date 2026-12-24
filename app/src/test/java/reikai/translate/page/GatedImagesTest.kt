@file:OptIn(EngineTransport::class)

package reikai.translate.page

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.library.StoredType
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.TranslationCacheRepository
import reikai.translate.PaidRequests
import reikai.translate.SpendGate
import reikai.translate.Stopped
import reikai.translate.Tap
import reikai.translate.TranslationStorage
import reikai.translate.engine.AiContract
import reikai.translate.engine.BoxStyle
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TranslationEngine

class GatedImagesTest {

    private val asked = mutableListOf<String>()

    private val engine = object : ReadsImages {
        override val boxes = BoxStyle.entries.first()
        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String = "answer".also { asked += prompt }
    }

    @Test
    fun `an ask after the caller stopped wanting the chapter reaches no engine`() = runTest {
        var wanted = true
        val nothingStored = object : TranslationCacheRepository {
            override suspend fun get(keys: Collection<String>) = emptyMap<String, String>()
            override suspend fun put(entries: Map<String, String>, chapter: CachedChapter?) = Unit
            override suspend fun forget(
                keys: Collection<String>,
                chapters: Collection<CachedChapter>,
            ) { }
            override suspend fun clear() = Unit
        }
        val answers =
            ImageAnswers(
                TranslationStorage(nothingStored, mockk(relaxed = true), NoPendingCarries).session(),
                IMAGE_CHAPTER,
                "en",
                Long.MAX_VALUE,
                "reader",
                null,
                PaidRequests(),
                { true },
            ) { true }
        val gated = GatedImages(engine, SpendGate({ wanted }) { true }, answers)
        val _ = gated.readAboutImage(ByteArray(0), "whole page") { it }
        wanted = false

        shouldThrow<Stopped> { gated.readAboutImage(ByteArray(0), "close-up") { it } }

        asked shouldBe listOf("whole page")
    }

    @Test
    fun `each image ask carries its gate, so the HTTP layer checks it at every retry`() = runTest {
        val gate = SpendGate({ true }) { true }
        var carried: SpendGate? = null
        val seeing = object : ReadsImages by engine {
            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String {
                carried = currentCoroutineContext()[SpendGate]
                return "answer"
            }
        }
        val answers =
            ImageAnswers(
                TranslationStorage(MemoryTranslationCache(), mockk(relaxed = true), NoPendingCarries).session(),
                IMAGE_CHAPTER,
                "en",
                Long.MAX_VALUE,
                "r",
                null,
                PaidRequests(),
                { true },
            ) { true }

        val _ = GatedImages(seeing, gate, answers).readAboutImage(ByteArray(0), "whole page") { it }

        carried?.isOpen shouldBe gate.isOpen
    }

    // One for a page read again under the tap that paid for it, as the queue or a reopened reader reads it. A stopped
    // engine still reads pages for the backup to translate, and no answer about an image counts towards its stop
    @Test
    fun `an image answer cut off is paid for once under each tap, and stops no engine`() = runTest {
        val cut = mockk<TranslationEngine>(relaxed = true, moreInterfaces = arrayOf(ReadsImages::class)) {
            every { chargesPerUse } returns true
            every { cacheKey } returns "cut"
            coEvery { (this@mockk as ReadsImages).askAboutImage(any(), any()) } answers {
                asked += secondArg<String>()
                throw AiContract.cutOff()
            }
        }
        val storage = TranslationStorage(MemoryTranslationCache(), mockk(relaxed = true), NoPendingCarries)
        suspend fun read(tap: Tap, prompt: String) = GatedImages(
            cut as ReadsImages,
            SpendGate({ true }, cutOffs = tap) { true },
            ImageAnswers(storage.session(), IMAGE_CHAPTER, "en", Long.MAX_VALUE, "reader", null, PaidRequests(), {
                true
            }) { false },
        ).readAboutImage(ByteArray(1), prompt) { it }
        val tap = Tap()

        repeat(2) { read(tap, "page 1") shouldBe null }
        repeat(2) { read(tap, "page 2") shouldBe null }
        tap.mayAsk(cut) shouldBe true
        repeat(2) { tap.cutOff(cut, listOf("text $it")) }
        read(tap, "page 3") shouldBe null
        read(Tap(), "page 1") shouldBe null

        asked shouldBe listOf("page 1", "page 2", "page 3", "page 1")
    }

    // Two runs of one chapter, as a reader and the queue are, ask the same page the same question at once
    @Test
    fun `a question out with the engine for one run is waited for by another, not paid for twice`() = runTest {
        val rows = mutableMapOf<String, String>()
        val cache = object : TranslationCacheRepository {
            override suspend fun get(keys: Collection<String>) = rows.filterKeys { it in keys }
            override suspend fun put(entries: Map<String, String>, chapter: CachedChapter?) = rows.putAll(entries)
            override suspend fun forget(
                keys: Collection<String>,
                chapters: Collection<CachedChapter>,
            ) { }
            override suspend fun clear() = rows.clear()
        }
        val storage = TranslationStorage(cache, mockk(relaxed = true), NoPendingCarries)
        val answer = CompletableDeferred<Unit>()
        val held = object : ReadsImages by engine {
            override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String {
                asked += prompt
                answer.await()
                return "answer"
            }
        }
        val paid = PaidRequests()
        fun run() = GatedImages(
            held,
            SpendGate({ true }) { true },
            ImageAnswers(storage.session(), IMAGE_CHAPTER, "en", Long.MAX_VALUE, "reader", null, paid, {
                true
            }) { true },
        )
        val first = async { run().readAboutImage(ByteArray(1), "whole page") { it } }
        runCurrent()
        val second = async { run().readAboutImage(ByteArray(1), "whole page") { it } }
        runCurrent()

        answer.complete(Unit)

        listOf(first.await(), second.await()) shouldBe listOf("answer", "answer")
        asked shouldBe listOf("whole page")
    }
}
