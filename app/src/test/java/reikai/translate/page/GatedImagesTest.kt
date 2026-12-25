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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.library.StoredType
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.TranslationCacheRepository
import reikai.translate.Consent
import reikai.translate.PaidRequests
import reikai.translate.Payees
import reikai.translate.SharedRecord
import reikai.translate.SpendGate
import reikai.translate.SpentAnswers
import reikai.translate.Stopped
import reikai.translate.Tap
import reikai.translate.TranslationCaller
import reikai.translate.TranslationStorage
import reikai.translate.engine.AiContract
import reikai.translate.engine.BoxStyle
import reikai.translate.engine.Credentials
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.Spending
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode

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
        val cut = chargingEngine { throw AiContract.cutOff() }
        val storage = TranslationStorage(MemoryTranslationCache(), mockk(relaxed = true), NoPendingCarries)
        suspend fun read(tap: Tap, prompt: String) = GatedImages(
            cut as ReadsImages,
            SpendGate({ true }, record = tap) { true },
            ImageAnswers(storage.session(), IMAGE_CHAPTER, "en", Long.MAX_VALUE, "reader", null, PaidRequests(), {
                true
            }) { false },
        ).readAboutImage(ByteArray(1), prompt) { it }
        val tap = Tap()

        repeat(2) { read(tap, "page 1") shouldBe null }
        repeat(2) { read(tap, "page 2") shouldBe null }
        tap.refusal(cut) shouldBe null
        repeat(2) { tap.cutOff(cut) }
        read(tap, "page 3") shouldBe null
        read(Tap(), "page 1") shouldBe null

        asked shouldBe listOf("page 1", "page 2", "page 3", "page 1")
    }

    @ParameterizedTest(name = "{0}, the engine charges {1}: {2}")
    @CsvSource(
        "API_KEY_INVALID, true, KEY_REFUSED",
        "API_KEY_MISSING, true, KEY_REFUSED",
        "NETWORK_ERROR, true, ",
        "API_KEY_INVALID, false, ",
    )
    fun `a page read on a refused key says so to the tap that agreed to pay it`(
        error: ErrorCode,
        charges: Boolean,
        ending: Tap.Ending?,
    ) = runTest {
        val refusing = chargingEngine { throw TranslationFailure("refused", error) }
        every { refusing.chargesPerUse } returns charges
        var ended: Tap.Ending? = null
        val answers = ImageAnswers(
            TranslationStorage(MemoryTranslationCache(), mockk(relaxed = true), NoPendingCarries).session(),
            IMAGE_CHAPTER,
            "en",
            Long.MAX_VALUE,
            "reader",
            null,
            PaidRequests(),
            { true },
        ) { false }
        val images =
            GatedImages(refusing as ReadsImages, SpendGate({ true }, record = Tap { ended = it }) { true }, answers)

        val _ = runCatching { images.readAboutImage(ByteArray(1), "page") { it } }

        ended shouldBe ending
    }

    /** How an engine that charges answers a question to no use. */
    enum class Unusable(val reply: () -> String) {
        GARBLED({ "?" }),
        CUT_OFF({ throw AiContract.cutOff() }),
        UNREADABLE({ throw TranslationFailure("no JSON", ErrorCode.BAD_ANSWER) }),
        MALFORMED({ throw IllegalArgumentException("No message in the answer") }),
        DECLINED({ throw TranslationFailure("declined", ErrorCode.DECLINED) }),
    }

    // What the reader made of the reply too, as one that is no text settles a block as holding none
    @ParameterizedTest
    @EnumSource(Unusable::class)
    fun `a question answered to no use ends the same under its tap, asked once in each chapter`(case: Unusable) =
        runTest {
            val charging = chargingEngine(case.reply)
            val storage = TranslationStorage(MemoryTranslationCache(), mockk(relaxed = true), NoPendingCarries)
            suspend fun read(tap: Tap, chapterId: Long): Pair<Any?, List<String>> {
                val replies = mutableListOf<String>()
                val answers = ImageAnswers(
                    storage.session(),
                    IMAGE_CHAPTER.copy(chapterId = chapterId),
                    "en",
                    Long.MAX_VALUE,
                    "reader",
                    null,
                    PaidRequests(),
                    { true },
                ) { false }
                val images = GatedImages(charging as ReadsImages, SpendGate({ true }, record = tap) { true }, answers)
                val end = runCatching {
                    images.readAboutImage(ByteArray(1), "page") { reply -> null.also { replies += reply } }
                }
                val failure = end.exceptionOrNull()
                return ((failure as? TranslationFailure)?.code ?: failure) to replies.distinct()
            }
            val tap = Tap()

            val first = read(tap, 1)
            read(tap, 1) shouldBe first
            asked.size shouldBe 1
            read(tap, 2) shouldBe first
            read(Tap(), 1) shouldBe first
            asked.size shouldBe 3
        }

    enum class Closed { LEFT_SHORT, LEFT_SHORT_APP_KILLED, ROW_UNREADABLE, DECLINED }

    // Left short of an answer that gave no error and no reply, which says why no more than an unreadable row does
    @ParameterizedTest
    @EnumSource(Closed::class)
    fun `a chapter at its end under its tap is asked no new question about a page`(case: Closed) = runTest {
        val charging = chargingEngine { "answer" }
        val storage = TranslationStorage(MemoryTranslationCache(), mockk(relaxed = true), NoPendingCarries)
        val session = storage.session()
        val answers = ImageAnswers(
            session,
            IMAGE_CHAPTER,
            "en",
            Long.MAX_VALUE,
            "reader",
            null,
            PaidRequests(),
            { true },
        ) { false }
        val record = when (case) {
            Closed.LEFT_SHORT -> Tap().also { it.close(answers.place, null) }
            Closed.DECLINED -> Tap().also { it.close(answers.place, ErrorCode.DECLINED) }
            Closed.LEFT_SHORT_APP_KILLED -> {
                session.spent(IMAGE_CHAPTER, "en", Tap()).close(Tap(), null)
                storage.session().spent(IMAGE_CHAPTER, "en", Tap(onChapter = false)).over(Tap(onChapter = false))
            }
            Closed.ROW_UNREADABLE -> {
                val rows = mapOf(SpentAnswers.endOf("en") to SpentAnswers.answerOf("garbage"))
                SpentAnswers(answers.place, "en", rows) { true }.over(Tap())
            }
        }
        val images = GatedImages(charging as ReadsImages, SpendGate({ true }, record = record) { true }, answers)

        val _ = runCatching { images.readAboutImage(ByteArray(1), "new page") { it } }

        asked shouldBe emptyList()
    }

    @Test
    fun `a question the network failed was paid for nothing, so it is asked again under the same tap`() = runTest {
        val charging = chargingEngine { throw TranslationFailure("down", ErrorCode.NETWORK_ERROR) }
        val gate = SpendGate({ true }, record = Tap()) { true }

        repeat(2) {
            val answers = ImageAnswers(
                TranslationStorage(MemoryTranslationCache(), mockk(relaxed = true), NoPendingCarries).session(),
                IMAGE_CHAPTER,
                "en",
                Long.MAX_VALUE,
                "reader",
                null,
                PaidRequests(),
                { true },
            ) { false }
            shouldThrow<TranslationFailure> {
                GatedImages(charging as ReadsImages, gate, answers).readAboutImage(ByteArray(1), "page") { it }
            }.code shouldBe ErrorCode.NETWORK_ERROR
        }

        asked.size shouldBe 2
    }

    @Test
    fun `a question answered to no use is asked once more after Translate again, under the same tap`() = runTest {
        val charging = chargingEngine { "garbled" }
        val storage = TranslationStorage(MemoryTranslationCache(), mockk(relaxed = true), NoPendingCarries)
        val gate = SpendGate({ true }, record = Tap()) { true }
        suspend fun ask() {
            val answers = ImageAnswers(
                storage.session(),
                IMAGE_CHAPTER,
                "en",
                storage.planStamp(),
                "reader",
                null,
                PaidRequests(),
                { true },
            ) { false }
            val asking = GatedImages(charging as ReadsImages, gate, answers)
            asking.readAboutImage<String>(ByteArray(1), "page") { null } shouldBe null
        }

        repeat(2) { ask() }
        storage.renew(listOf(IMAGE_CHAPTER), "en") {}
        repeat(2) { ask() }

        asked.size shouldBe 2
    }

    // The tap was taken back once the page was found wanted, as another thread can
    @Test
    fun `an ask whose tap ends just before it is stopped, not taken for one answered to no use`() = runTest {
        val charging = chargingEngine { "answer" }
        var agreed = true
        val consent = Consent.Agreed(Tap()) { Payees(Spending.payee(charging)).takeIf { agreed } }
        val gate = SpendGate(
            { true.also { agreed = false } },
            record = SharedRecord({ listOf(TranslationCaller(consent) { true }) }, { listOf(consent) }),
        ) { consent.mayPay(it) }
        val answers = ImageAnswers(
            TranslationStorage(MemoryTranslationCache(), mockk(relaxed = true), NoPendingCarries).session(),
            IMAGE_CHAPTER,
            "en",
            Long.MAX_VALUE,
            "reader",
            null,
            PaidRequests(),
            { true },
        ) { false }

        shouldThrow<Stopped> {
            GatedImages(charging as ReadsImages, gate, answers).readAboutImage(ByteArray(1), "page") { it }
        }.notAgreed shouldBe true

        asked shouldBe emptyList()
    }

    private fun chargingEngine(reply: () -> String) =
        mockk<TranslationEngine>(relaxed = true, moreInterfaces = arrayOf(ReadsImages::class)) {
            every { chargesPerUse } returns true
            every { cacheKey } returns "charging"
            every { credentials } returns Credentials.NONE
            coEvery { (this@mockk as ReadsImages).askAboutImage(any(), any()) } answers {
                asked += secondArg<String>()
                reply()
            }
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
