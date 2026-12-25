@file:OptIn(EngineTransport::class)

package reikai.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.library.StoredType
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.Spending
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.translate.engine.TranslationResult.Broken
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.engine.metered

/** The one path every engine request takes, over a fake engine answering one text a request. */
class PaidRequestsTest {

    private class Engine(
        override val chargesPerUse: Boolean = false,
        override val id: Long = 1L,
        override var cacheKey: String = "engine",
        private val prefix: String = "EN",
        override val batchCount: Int = 1,
    ) : TranslationEngine {
        override val name = "Engine"
        override val requiresApiKey = false
        override val isOffline = true
        override val tags = TagHandling.AS_WRITTEN
        val requests = mutableListOf<List<String>>()
        var gaps = emptySet<String>()

        // Each request's answer in turn; past the script, every text answered but [gaps]
        val script = ArrayDeque<suspend (List<String>) -> TranslationResult>()

        override suspend fun translate(request: TranslationRequest): TranslationResult {
            requests += request.texts
            // As an AI server reports a request's tokens
            metered(10, 5)
            script.removeFirstOrNull()?.let { return it(request.texts) }
            return TranslationResult.Success(
                request.texts.map { it.takeIf { _ -> it !in gaps }?.let { t -> "$prefix $t" } },
            )
        }
    }

    private val chapter = ChapterKey(StoredType.NOVELS, 1)
    private val kept = mutableMapOf<String, String>()

    private suspend fun PaidRequests.ask(
        engine: TranslationEngine,
        vararg texts: String,
        judge: suspend (Ask, String) -> String? = { _, answer -> answer },
        store: suspend (Map<Ask, String>) -> Boolean = { answers ->
            answers.forEach { (ask, a) -> kept[ask.key] = a }
            true
        },
        under: String = engine.cacheKey,
    ) = texts(
        engine,
        texts.map { Ask(it, "key $it") },
        { TranslationRequest(it, "ko", "en") },
        cached = { asks -> asks.filter { it.key in kept }.associateWith { kept.getValue(it.key) } },
        judge = judge,
        store = store,
        chapter = chapter,
        under = under,
    )

    // 가 kept, 나 answered, 다 left out and asked again once: three requests, of three units, one of them a re-ask
    @Test
    fun `a chapter's spend counts requests, units sent, kept units, re-asks and the tokens engines report`() = runTest {
        val paid = PaidRequests()
        val engine = Engine().apply { gaps = setOf("다") }
        kept["key 가"] = "EN 가"
        val _ = paid.ask(engine, "가", "나", "다")

        paid.spend.value[chapter] shouldBe Spend(
            requests = 3,
            units = 3,
            cached = 1,
            reasked = 1,
            promptTokens = 30,
            answerTokens = 15,
        )
    }

    // An engine with no HTTP layer of its own is still refused at the next request once nobody agreed to pay it
    @Test
    fun `an engine that starts charging mid-call is sent nothing more until a tap agrees to it`() = runTest {
        val engine = Engine(chargesPerUse = true)
        var agreed = true
        val gate = SpendGate({ true }) { agreed }

        val asked = withContext(gate) {
            PaidRequests().texts(
                engine,
                listOf(Ask("가", "가"), Ask("나", "나")),
                { TranslationRequest(it, "ko", "en") },
                cached = { emptyMap() },
                judge = { _, answer -> answer.also { agreed = false } },
                store = { true },
            )
        }

        engine.requests shouldBe listOf(listOf("가"))
        asked.end shouldBe Asked.End.Stopped(notAgreed = true)
    }

    // The server answered, and was paid, before the engine found the answer cut off or garbled
    @Test
    fun `a question the server answered counts toward the chapter's spend even when its answer cannot be read`() =
        runTest {
            val paid = PaidRequests()

            val _ = runCatching {
                paid.question("q", { null }, { true }, { true }, chapter) {
                    metered(10, 5)
                    throw TranslationFailure("cut off", ErrorCode.CUT_OFF)
                }
            }

            paid.spend.value[chapter] shouldBe Spend(requests = 1, units = 1, promptTokens = 10, answerTokens = 5)
        }

    // The phone is full: the answer in hand is used, and paying for more would keep none of it
    @Test
    fun `an answer nothing could store is used, and no later text is sent`() = runTest {
        val engine = Engine()

        val asked = PaidRequests().ask(
            engine,
            "가",
            "나",
            store = { throw TranslationFailure("full", ErrorCode.STORAGE_FAILED) },
        )

        engine.requests shouldBe listOf(listOf("가"))
        asked.answers.mapKeys { it.key.text } shouldBe mapOf("가" to "EN 가")
        (asked.end as Asked.End.Failed).error.code shouldBe ErrorCode.STORAGE_FAILED
    }

    /** How the call that owns a text's claim ends while a second call waits on it. */
    enum class OwnerEnd(val waiterAsks: Boolean) {
        ANSWERED(false),
        NETWORK_ERROR(true),
        DECLINED(true),
        UNREADABLE_ON_A_CHARGING_ENGINE(true),
        LOST_FROM_A_CUT_ANSWER(true),
        CANCELLED(true),

        // Its chapter deleted or translated again while the answer was out, so the store refused it
        REFUSED_BY_THE_STORE(true),
    }

    // Nothing of it is left to ask, so the call goes on as after any other answer
    @Test
    fun `a cut-off answer that gave every line does not stop an engine that charges`() = runTest {
        val engine = Engine(chargesPerUse = true)
        engine.script += { texts -> TranslationResult.Success(texts.map { "EN $it" }, broken = Broken.CUT_OFF) }

        val asked = PaidRequests().ask(engine, "가", "나")

        (asked.answers.values.toList() to asked.end) shouldBe (listOf("EN 가", "EN 나") to null)
    }

    @Test
    fun `a text whose second answer is broken too is not asked a third time, and says the engine failed`() = runTest {
        val engine = Engine()
        engine.script += { texts -> TranslationResult.Success(texts.map { null }) }
        engine.script += { texts -> TranslationResult.Success(texts.map { null }, broken = Broken.MISQUOTED) }

        val asked = PaidRequests().ask(engine, "가")

        (asked.end as Asked.End.Failed).error.code shouldBe ErrorCode.BAD_ANSWER
        engine.requests.size shouldBe 2
    }

    // Its whole lines are paid for: kept where they can be, else used, and the tap told, whatever broke the rest
    @ParameterizedTest(name = "{0} with the phone full {1}: ends {2} after {3} requests")
    @CsvSource(
        "CUT_OFF, false, CUT_OFF, 1",
        "CUT_OFF, true, STORAGE_FAILED, 1",
        "MISQUOTED, false, , 2",
        "MISQUOTED, true, STORAGE_FAILED, 1",
    )
    fun `a broken answer of an engine that charges ends the call by what became of its whole lines`(
        broken: Broken,
        full: Boolean,
        ends: ErrorCode?,
        requests: Int,
    ) = runTest {
        val charging = Engine(chargesPerUse = true)
        charging.script += { TranslationResult.Success(listOf("EN 가", null), broken = broken) }
        val engine = object : TranslationEngine by charging {
            override val batchCount = 2
        }
        var told = false
        // One cut off already, so another stops the engine
        val tap = Tap().apply { cutOff(engine) }

        val asked = withContext(SpendGate({ true }, unstored = { told = true }, record = tap) { true }) {
            PaidRequests().ask(
                engine,
                "가",
                "나",
                "다",
                store = { answers ->
                    if (full) throw TranslationFailure("full", ErrorCode.STORAGE_FAILED)
                    answers.forEach { (ask, answer) -> kept[ask.key] = answer }
                    true
                },
            )
        }

        asked.answers.entries.first().let { (ask, answer) -> ask.text to answer } shouldBe ("가" to "EN 가")
        ((asked.end as? Asked.End.Failed)?.error?.code to charging.requests.size) shouldBe (ends to requests)
        (told to kept["key 가"]) shouldBe (full to "EN 가".takeUnless { full })
        (tap.refusal(engine) == null) shouldBe (ends != ErrorCode.CUT_OFF)
    }

    @ParameterizedTest(name = "after an answer {0}, stopped by the next cut off {1}")
    @CsvSource("whole, false", "cut off with every line, false", "misquoted, true", "blank, false")
    fun `only an answer that gave all it was asked for starts the count of cut-off ones again`(
        between: String,
        stops: Boolean,
    ) = runTest {
        val engine = Engine(chargesPerUse = true)
        val tap = Tap().apply { cutOff(engine) }
        engine.script += {
            when (between) {
                "whole" -> TranslationResult.Success(listOf("EN"))
                "blank" -> TranslationResult.Success(listOf(""))
                "misquoted" -> TranslationResult.Success(listOf(null), broken = Broken.MISQUOTED)
                else -> TranslationResult.Success(listOf("EN"), broken = Broken.CUT_OFF)
            }
        }
        val _ = withContext(SpendGate({ true }, record = tap) { true }) { PaidRequests().ask(engine, "가") }

        tap.cutOff(engine)

        (tap.refusal(engine) != null) shouldBe stops
    }

    // Agreed to and wanted, so a chapter that ends on it must fail with why, not wait for a tap or be run again
    @Test
    fun `a stopped engine is sent nothing, and the call ends as cut off`() = runTest {
        val engine = Engine(chargesPerUse = true)
        val tap = Tap().apply { repeat(2) { cutOff(engine) } }

        val asked = withContext(SpendGate({ true }, record = tap) { true }) { PaidRequests().ask(engine, "가") }

        (asked.end as? Asked.End.Failed)?.error?.code shouldBe ErrorCode.CUT_OFF
        engine.requests.size shouldBe 0
    }

    // Its first line kept, the rest of a cut-off answer was paid for too; a line never sent is another question
    @Test
    fun `the lines a cut-off answer left out are not sent again under its tap, the others are`() = runTest {
        val engine = Engine(chargesPerUse = true, batchCount = 2)
        engine.script += { TranslationResult.Success(listOf("EN 가", null), broken = Broken.CUT_OFF) }
        val paid = PaidRequests()
        suspend fun ask(tap: Tap, vararg texts: String) =
            withContext(SpendGate({ true }, record = tap) { true }) { paid.ask(engine, *texts) }
        val tap = Tap()
        val _ = ask(tap, "가", "나")

        val again = ask(tap, "나", "다")
        val _ = ask(Tap(), "나")

        engine.requests shouldBe listOf(listOf("가", "나"), listOf("다"), listOf("나"))
        (again.end as? Asked.End.Failed)?.error?.code shouldBe ErrorCode.CUT_OFF
        again.answers.keys.map { it.text } shouldBe listOf("다")
    }

    // Each tap is one caller's, an answer already out as its engine was stopped arriving after. Two that refuse for
    // reasons of their own allow nothing between them, and one that did not agree to the engine allows nothing
    @ParameterizedTest(name = "answers {0}, another tap''s {1}: asked {2}")
    @CsvSource(
        "cut cut, none, false",
        "cut cut whole, none, false",
        "cut cut, cut, true",
        "cut cut, cut cut, false",
        "cut cut, cut-this, false",
        "cut-this, unpaid, false",
    )
    fun `an engine is asked while one tap still allows it`(own: String, other: String, asked: Boolean) = runTest {
        val engine = Engine(chargesPerUse = true)
        val consents = listOf(own, other).filter { it != "none" }.map { answers ->
            val tap = Tap()
            answers.split(" ").forEach { answer ->
                when (answer) {
                    "whole" -> tap.whole(engine)
                    "cut" -> tap.cutOff(engine)
                    "cut-this" -> tap.unusable(engine, mapOf("key 가" to Unusable()))
                }
            }
            Consent.Agreed(tap) { Payees(Spending.payee(engine)).takeUnless { answers == "unpaid" } }
        }
        val record = SharedRecord({ consents.map { TranslationCaller(it) { true } } }, { consents })

        val _ = withContext(SpendGate({ true }, record = record) { true }) { PaidRequests().ask(engine, "가") }

        engine.requests.isNotEmpty() shouldBe asked
    }

    // A text is let go as asked only once its answer is kept, so a waiter reads it back; any other end lets the waiter
    // claim it and ask, since nothing was kept for it to read
    @ParameterizedTest(name = "owner {0}")
    @EnumSource(OwnerEnd::class)
    fun `a waiting call asks a text itself exactly when its owner kept no answer for it`(end: OwnerEnd) = runTest {
        val paid = PaidRequests()
        val engine = Engine(
            chargesPerUse =
            end == OwnerEnd.UNREADABLE_ON_A_CHARGING_ENGINE || end == OwnerEnd.LOST_FROM_A_CUT_ANSWER,
        )
        val held = CompletableDeferred<Unit>()
        engine.script += { texts ->
            held.await()
            when (end) {
                OwnerEnd.ANSWERED, OwnerEnd.CANCELLED, OwnerEnd.REFUSED_BY_THE_STORE -> TranslationResult.Success(
                    texts.map {
                        "EN $it"
                    },
                )
                OwnerEnd.NETWORK_ERROR -> TranslationResult.Error("down", ErrorCode.NETWORK_ERROR)
                OwnerEnd.DECLINED -> TranslationResult.Error("no", ErrorCode.DECLINED)
                OwnerEnd.UNREADABLE_ON_A_CHARGING_ENGINE -> TranslationResult.Error("?", ErrorCode.BAD_ANSWER)
                OwnerEnd.LOST_FROM_A_CUT_ANSWER ->
                    TranslationResult.Success(texts.map { null }, broken = Broken.CUT_OFF)
            }
        }
        val owner = async {
            if (end ==
                OwnerEnd.REFUSED_BY_THE_STORE
            ) {
                paid.ask(engine, "가", store = { false })
            } else {
                paid.ask(engine, "가")
            }
        }
        runCurrent()
        val waiter = async { paid.ask(engine, "가") }
        runCurrent()

        if (end == OwnerEnd.CANCELLED) owner.cancel() else held.complete(Unit)
        val asked = waiter.await()

        asked.answers.values.toList() shouldBe listOf("EN 가")
        engine.requests.size shouldBe if (end.waiterAsks) 2 else 1
    }

    // A question whose reply its keeper refused (the chapter ended meanwhile) is let go unanswered, as a text is
    @Test
    fun `a waiting question is asked again when its owner's reply could not be kept`() = runTest {
        val paid = PaidRequests()
        val held = CompletableDeferred<Unit>()
        var asked = 0
        val owner = async {
            paid.question("q", { null }, { true }, { false }, chapter) {
                held.await()
                "reply ${++asked}"
            }
        }
        runCurrent()
        val waiter = async { paid.question("q", { null }, { true }, { true }, chapter) { "reply ${++asked}" } }
        runCurrent()

        held.complete(Unit)
        val _ = owner.await()

        waiter.await() shouldBe "reply 2"
    }

    @ParameterizedTest
    @EnumSource(ErrorCode::class, names = ["NETWORK_ERROR", "RATE_LIMITED", "DECLINED", "BAD_ANSWER"])
    fun `a text is asked again under the same tap exactly when no answer to it was paid for`(code: ErrorCode) =
        runTest {
            val engine = Engine(chargesPerUse = true)
            repeat(2) { engine.script += { TranslationResult.Error("no", code) } }
            val gate = SpendGate({ true }, record = Tap()) { true }

            val ends = List(2) { withContext(gate) { PaidRequests().ask(engine, "가") }.end }

            ends.map { (it as? Asked.End.Failed)?.error?.code } shouldBe listOf(code, code)
            engine.requests.size shouldBe if (code.isReply) 1 else 2
        }

    // Two cut-off texts stop an engine for its texts alone
    @Test
    fun `a stopped engine still leaves an image question to ask, and no text`() = runTest {
        val engine = Engine(chargesPerUse = true)
        fun consent(tap: Tap) = Consent.Agreed(tap) { Payees(Spending.payee(engine)) }
        fun shared() = SharedRecord({ emptyList() }, { listOf(consent(Tap())) })
        val question = mapOf("q" to Unusable())
        val image = shared().also { it.at("page").ofImages().unusable(engine, question) }
        val text = shared().also { it.unusable(engine, question) }

        val later = TranslationCaller(consent(Tap().apply { repeat(2) { cutOff(engine) } })) { true }

        (image.leaves(later) to text.leaves(later)) shouldBe (true to false)
    }

    // Its reply is of no use to the waiter, whose own tap may never have paid for it
    @Test
    fun `a call answered by what its tap paid for before costs nothing and lets a waiting one ask`() = runTest {
        val paid = PaidRequests()
        val held = CompletableDeferred<Unit>()
        val owner = async {
            // Held once it claimed the question, as a slow database does
            var reads = 0
            val cached = suspend { null.also { if (++reads == 2) held.await() } }
            paid.question("q", cached, {
                false
            }, { false }, chapter, spent = { Unusable(reply = "garbled") }) { "never" }
        }
        runCurrent()
        val waiter = async { paid.question("q", { null }, { true }, { true }, chapter) { "asked" } }
        runCurrent()
        held.complete(Unit)

        (owner.await() to waiter.await()) shouldBe ("garbled" to "asked")
        paid.spend.value.getValue(chapter).requests shouldBe 1
    }

    // Kept under NonCancellable: what was paid for lands even when its call is cancelled as it is being kept
    @Test
    fun `an answer cancelled while it is being kept is kept, and a waiting call reads it back`() = runTest {
        val paid = PaidRequests()
        val engine = Engine()
        val keeping = CompletableDeferred<Unit>()
        val owner = async {
            paid.ask(engine, "가", store = { answers ->
                keeping.await()
                answers.forEach { (ask, a) -> kept[ask.key] = a }
                true
            })
        }
        runCurrent()
        val waiter = async { paid.ask(engine, "가") }
        runCurrent()

        owner.cancel()
        keeping.complete(Unit)
        val asked = waiter.await()

        kept["key 가"] shouldBe "EN 가"
        asked.answers.values.toList() shouldBe listOf("EN 가")
        engine.requests.size shouldBe 1
    }

    // The owner's claim lasts through its one re-ask, so a call needing the text meanwhile waits for the second answer
    @Test
    fun `a text whose answer was refused is let go only after its owner asked it again`() = runTest {
        val paid = PaidRequests()
        val engine = Engine()
        val held = CompletableDeferred<Unit>()
        val reasked = CompletableDeferred<Unit>()
        engine.script += { texts ->
            held.await()
            TranslationResult.Success(texts.map { "garbled" })
        }
        engine.script += { texts ->
            reasked.await()
            TranslationResult.Success(texts.map { "EN $it" })
        }
        val judge: suspend (Ask, String) -> String? = { _, answer -> answer.takeIf { it != "garbled" } }
        val owner = async { paid.ask(engine, "가", judge = judge) }
        runCurrent()
        val waiter = async { paid.ask(engine, "가", judge = judge) }
        runCurrent()

        held.complete(Unit)
        runCurrent()
        reasked.complete(Unit)
        val _ = owner.await()
        val asked = waiter.await()

        asked.answers.values.toList() shouldBe listOf("EN 가")
        engine.requests.size shouldBe 2
    }

    // A text refused after its owner's re-ask was asked as often as a run asks it: a waiter takes nothing, pays nothing
    @Test
    fun `a text still refused after its owner's re-ask is not paid for again by a waiting call`() = runTest {
        val paid = PaidRequests()
        val engine = Engine()
        val held = CompletableDeferred<Unit>()
        engine.script += { texts ->
            held.await()
            TranslationResult.Success(texts.map { "garbled" })
        }
        engine.script += { texts -> TranslationResult.Success(texts.map { "garbled" }) }
        val judge: suspend (Ask, String) -> String? = { _, answer -> answer.takeIf { it != "garbled" } }
        val owner = async { paid.ask(engine, "가", judge = judge) }
        runCurrent()
        val waiter = async { paid.ask(engine, "가", judge = judge) }
        runCurrent()

        held.complete(Unit)
        val _ = owner.await()
        val asked = waiter.await()

        asked.answers shouldBe emptyMap()
        engine.requests.size shouldBe 2
    }

    // A batch answered under settings changed meanwhile is not this key's, so a waiter is not told it was asked; and
    // once the settings changed, nothing more is sent under the old key
    @Test
    fun `a batch dropped as answered under changed settings lets its texts go unasked`() = runTest {
        val paid = PaidRequests()
        val engine = Engine()
        val held = CompletableDeferred<Unit>()
        engine.script += { texts ->
            held.await()
            engine.cacheKey = "changed"
            TranslationResult.Success(texts.map { "EN $it" })
        }
        val owner = async { paid.ask(engine, "가", under = "engine") }
        runCurrent()
        val waiter = async { paid.ask(engine, "가", under = "engine") }
        runCurrent()

        held.complete(Unit)
        val _ = owner.await()
        val asked = waiter.await()

        asked.end shouldBe Asked.End.SettingsChanged
        engine.requests.size shouldBe 1
    }

    // Settings' test taps of two engines at once, each with the same sample: each gets its own engine's answer
    @Test
    fun `two engines tested at once with one sample each answer for themselves`() = runTest {
        val paid = PaidRequests()
        val first = Engine()
        val second = Engine(id = 2L, cacheKey = "second", prefix = "SECOND")
        val held = CompletableDeferred<Unit>()
        first.script += { texts ->
            held.await()
            TranslationResult.Success(texts.map { "EN $it" })
        }
        val one = async { paid.translate(first, TranslationRequest(listOf("sample"), "en", "ko")) }
        runCurrent()
        val two = async { paid.translate(second, TranslationRequest(listOf("sample"), "en", "ko")) }
        runCurrent()

        held.complete(Unit)

        one.await() shouldBe TranslationResult.Success(listOf("EN sample"))
        two.await() shouldBe TranslationResult.Success(listOf("SECOND sample"))
    }
}
