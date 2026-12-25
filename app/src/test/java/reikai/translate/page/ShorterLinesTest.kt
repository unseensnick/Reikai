@file:OptIn(EngineTransport::class)

package reikai.translate.page

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.library.StoredType
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.translate.PaidRequests
import reikai.translate.SpendGate
import reikai.translate.Stopped
import reikai.translate.Tap
import reikai.translate.TranslationStorage
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult

class ShorterLinesTest {

    private val asked = mutableListOf<List<String>>()

    private fun engine(charges: Boolean = false, answer: (String) -> String? = { it.take(5) }) =
        object : TranslationEngine {
            override val id = 1L
            override val name = "AI"
            override val requiresApiKey = false
            override val isOffline = false
            override val tags = TagHandling.AS_WRITTEN
            override val takesPrompt = true
            override val chargesPerUse = charges
            override suspend fun translate(request: TranslationRequest): TranslationResult {
                asked += request.texts
                val texts = request.texts.map(answer)
                return if (texts.any { it == null }) {
                    TranslationResult.Error("down", TranslationResult.ErrorCode.NETWORK_ERROR)
                } else {
                    TranslationResult.Success(texts.map { it!! })
                }
            }
        }

    private val cache = MemoryTranslationCache()
    private val storage = TranslationStorage(cache, mockk(relaxed = true), NoPendingCarries)
    private val paid = PaidRequests()

    private fun lines(
        engine: TranslationEngine,
        agreed: Boolean = true,
        open: Boolean = true,
        keptOnly: Boolean = false,
        stamp: Long = Long.MAX_VALUE,
        carried: Set<String> = emptySet(),
    ) = ShorterLines(
        engine,
        "en",
        storage.session(),
        SpendGate({ open }, keptOnly) { agreed },
        paid,
        IMAGE_CHAPTER,
        stamp,
        carried,
    )

    @Test
    fun `the lines go in one request, each answered shorter`() = runTest {
        val shorter = lines(engine()).of(listOf("Where did everyone go", "Not here either"))

        asked shouldBe listOf(listOf("Where did everyone go", "Not here either"))
        shorter shouldBe listOf("Where", "Not h")
    }

    @Test
    fun `a line answered before is not asked again, the others are`() = runTest {
        val _ = lines(engine()).of(listOf("Where did everyone go"))

        val shorter = lines(engine()).of(listOf("Where did everyone go", "Not here either"))

        asked shouldBe listOf(listOf("Where did everyone go"), listOf("Not here either"))
        shorter shouldBe listOf("Where", "Not h")
    }

    // Kept as the chapter's, through the fence every write takes, so Delete translation or Translate again during the
    // request keeps nothing of it, and the next draw asks again
    @Test
    fun `a line answered after the chapter's translation was deleted is not kept`() = runTest {
        val stamp = storage.planStamp()
        val _ = storage.forget(listOf(IMAGE_CHAPTER)) {}
        val _ = lines(engine(), stamp = stamp).of(listOf("Where did everyone go"))

        val _ = lines(engine()).of(listOf("Where did everyone go"))

        asked shouldBe listOf(listOf("Where did everyone go"), listOf("Where did everyone go"))
    }

    @ParameterizedTest(name = "answered {0}: used {1}")
    @CsvSource("'Where did everyone go, really', false", "'   ', false", "'Where?', true")
    fun `an answer is used only when shorter, and kept either way`(answer: String, used: Boolean) = runTest {
        val engine = engine { answer }

        val shorter = lines(engine).of(listOf("Where did everyone go"))
        val _ = lines(engine).of(listOf("Where did everyone go"))

        shorter shouldBe listOf(answer.takeIf { used })
        asked.size shouldBe 1
    }

    @ParameterizedTest(name = "charging {0}: asked {1}")
    @CsvSource("true, 1", "false, 2")
    fun `a line answered with half a tag is laid as it is, a charging engine not asked again`(
        charges: Boolean,
        requests: Int,
    ) = runTest {
        val lines = lines(engine(charges) { "<b>Where" })

        lines.of(listOf("Where did everyone go")) shouldBe listOf(null)

        asked.size shouldBe requests
        lines.missing.keys shouldBe setOf("Where did everyone go")
    }

    // An export spends one tap over every chapter it holds
    @Test
    fun `a cramped line left out is asked once in each chapter under one tap`() = runTest {
        val leaves = object : TranslationEngine by engine(charges = true) {
            override suspend fun translate(request: TranslationRequest): TranslationResult {
                asked += request.texts
                return TranslationResult.Success(request.texts.map { null })
            }
        }
        val gate = SpendGate({ true }, record = Tap()) { true }

        listOf(1L, 1L, 2L).forEach { id ->
            val chapter = IMAGE_CHAPTER.copy(chapterId = id)
            val lines = ShorterLines(leaves, "en", storage.session(), gate, paid, chapter, Long.MAX_VALUE)
            lines.of(listOf("Where did everyone go")) shouldBe listOf(null)
        }

        asked.size shouldBe 2
    }

    @Test
    fun `a cramped line left out is asked once more after Translate again, under the same tap`() = runTest {
        val leaves = object : TranslationEngine by engine(charges = true) {
            override suspend fun translate(request: TranslationRequest): TranslationResult {
                asked += request.texts
                return TranslationResult.Success(request.texts.map { null })
            }
        }
        val gate = SpendGate({ true }, record = Tap()) { true }
        suspend fun draw() = ShorterLines(leaves, "en", storage.session(), gate, paid, IMAGE_CHAPTER, Long.MAX_VALUE)
            .of(listOf("Where did everyone go"))

        repeat(2) { draw() }
        storage.renew(listOf(IMAGE_CHAPTER), "en") {}
        draw()

        asked.size shouldBe 2
    }

    /** How a call for two cramped lines, one request each, of an engine that charges, comes to an end. */
    enum class End(val requests: Int, val lines: String) {
        NEVER_AGREED(0, "refused|refused"),
        AGREEMENT_WITHDRAWN_AFTER_THE_FIRST(1, "Where|refused"),
        SETTINGS_CHANGED_DURING_THE_FIRST(1, "stopped"),
    }

    // Nobody agreeing to pay leaves a line still to be asked, as a kept-only draw does, never kept cramped for good;
    // an answer under settings changed meanwhile is not this draw's, so the draw stops
    @ParameterizedTest(name = "{0}")
    @EnumSource(End::class)
    fun `a line nobody agreed to pay for waits for Translate, and a settings change stops the draw`(
        end: End,
    ) = runTest {
        var agreed = end != End.NEVER_AGREED
        var key = "engine"
        val charging = object : TranslationEngine by engine(charges = true) {
            override val batchCount = 1
            override val cacheKey get() = key

            override suspend fun translate(request: TranslationRequest): TranslationResult {
                asked += request.texts
                agreed = end != End.AGREEMENT_WITHDRAWN_AFTER_THE_FIRST
                if (end == End.SETTINGS_CHANGED_DURING_THE_FIRST) key = "changed"
                return TranslationResult.Success(request.texts.map { it.take(5) })
            }
        }
        val gate = SpendGate({ true }) { agreed }

        val both = listOf("Where did everyone go", "Not here either")

        val shortens = ShorterLines(charging, "en", storage.session(), gate, paid, IMAGE_CHAPTER, Long.MAX_VALUE)

        val shorter = runCatching { shortens.of(both) }

        asked.size shouldBe end.requests
        val refused = shortens.missing.filterValues { it == null }.keys
        val lines = shorter.getOrNull()?.zip(both)?.joinToString("|") { (short, line) ->
            short ?: "refused".takeIf { line in refused }.toString()
        }
        (lines ?: "stopped".takeIf { shorter.exceptionOrNull() is Stopped }) shouldBe end.lines
    }

    @ParameterizedTest(name = "engine charges {0}")
    @CsvSource("true", "false")
    fun `drawing only from what is kept, no engine is asked and a line kept shorter is still used`(
        charges: Boolean,
    ) = runTest {
        lines(engine(charges = charges)).of(listOf("Where did everyone go"))
        asked.clear()

        val drawing = lines(engine(charges = charges), agreed = false, keptOnly = true)
        val shorter = drawing.of(listOf("Where did everyone go", "Nobody is here at all"))

        shorter shouldBe listOf("Where", null)
        drawing.missing shouldBe mapOf("Nobody is here at all" to null)
        asked shouldBe emptyList()
    }

    @Test
    fun `a failed request leaves the line as it is and keeps nothing, so it is asked again`() = runTest {
        var down = true
        val engine = engine { if (down) null else "Where?" }

        val failing = lines(engine)
        val shorter = failing.of(listOf("Where did everyone go"))
        down = false
        val again = lines(engine).of(listOf("Where did everyone go"))

        shorter shouldBe listOf(null)
        failing.missing.mapValues { it.value?.code } shouldBe
            mapOf("Where did everyone go" to TranslationResult.ErrorCode.NETWORK_ERROR)
        again shouldBe listOf("Where?")
    }

    @Test
    fun `a line answered with the phone full is used, and says nothing more is to be asked`() = runTest {
        cache.full = true
        val lines = lines(engine())

        lines.of(listOf("Where did everyone go")) shouldBe listOf("Where")

        (lines.unstored to lines.missing) shouldBe (true to emptyMap())
    }

    // Else the run would go on to pay for the next page, with nowhere to keep that either
    @Test
    fun `a line left out with the phone full says the phone is full`() = runTest {
        cache.full = true
        val silent = object : TranslationEngine by engine() {
            override suspend fun translate(request: TranslationRequest) =
                TranslationResult.Success(request.texts.map { null })
        }
        val lines = lines(silent)

        lines.of(listOf("Where did everyone go")) shouldBe listOf(null)

        lines.missing.mapValues { it.value?.code } shouldBe
            mapOf("Where did everyone go" to TranslationResult.ErrorCode.STORAGE_FAILED)
    }

    @Test
    fun `a closed gate stops the draw rather than lettering it as laid`() = runTest {
        shouldThrow<Stopped> { lines(engine(), open = false).of(listOf("Where did everyone go")) }

        asked shouldBe emptyList()
    }

    // Matched to the lines by place, an answer of another count would letter one line's English in another's bubble; a
    // free engine is asked each line alone instead, one that charges fails rather than being asked again
    @ParameterizedTest(name = "engine charges {0}: requests {1}")
    @CsvSource("false, 3", "true, 1")
    fun `an answer of another count is matched to no line`(charges: Boolean, requests: Int) = runTest {
        val dropping = object : TranslationEngine by engine(charges) {
            override suspend fun translate(request: TranslationRequest): TranslationResult {
                asked += request.texts
                return TranslationResult.Success(listOf("Not h"))
            }
        }

        val drawing = lines(dropping)
        val shorter = drawing.of(listOf("Where did everyone go", "Not here either"))

        shorter shouldBe if (charges) listOf(null, null) else listOf("Not h", "Not h")
        drawing.missing.size shouldBe if (charges) 2 else 0
        asked.size shouldBe requests
    }

    /** A stop (no error) ends the draw as stopped; a later batch failing leaves its lines for the engine's own code. */
    @ParameterizedTest(name = "cut short by {0}")
    @CsvSource("STOPPED", "RATE_LIMITED")
    fun `a request cut short keeps the lines answered before it, so they are not paid for again`(
        cut: String,
    ) = runTest {
        val error = TranslationResult.ErrorCode.entries.find {
            it.name == cut
        }?.let { TranslationResult.Error("x", it) }
        var open = true
        // A line a request, the second cut short: the gate closed after the first, or the second request failing
        val cutShort = object : TranslationEngine by engine() {
            override val batchCount = 1

            override suspend fun translate(request: TranslationRequest): TranslationResult {
                asked += request.texts
                if (asked.size == 2 && error != null) return error
                open = error != null
                return TranslationResult.Success(request.texts.map { it.take(5) })
            }
        }
        val both = listOf("Where did everyone go", "Not here either")

        val gate = SpendGate({ open }) { true }
        val cut = ShorterLines(cutShort, "en", storage.session(), gate, paid, IMAGE_CHAPTER, Long.MAX_VALUE)
        val thrown = runCatching { cut.of(both) }.exceptionOrNull()
        asked.clear()
        val again = lines(engine()).of(both)

        cut.missing.mapValues { it.value?.code } shouldBe
            if (error == null) emptyMap() else mapOf("Not here either" to error.code)
        (thrown is Stopped) shouldBe (error == null)
        asked shouldBe listOf(listOf("Not here either"))
        again shouldBe listOf("Where", "Not h")
    }

    // A line the engine left out (after the one re-ask on a free engine, at once on one that charges) is marked so its
    // page is not kept as done with it cramped; the line answered is kept, so the redraw asks only the other
    @ParameterizedTest(name = "engine charges {0}: requests {1}")
    @CsvSource("false, 2", "true, 1")
    fun `a line the engine left unanswered is marked so, keeping the line it answered`(
        charges: Boolean,
        requests: Int,
    ) = runTest {
        val gappy = object : TranslationEngine by engine(charges) {
            override suspend fun translate(request: TranslationRequest): TranslationResult {
                asked += request.texts
                return TranslationResult.Success(
                    request.texts.map {
                        it.take(5).takeUnless { _ -> it.startsWith("Not") }
                    },
                )
            }
        }
        val both = listOf("Where did everyone go", "Not here either")

        val drawing = lines(gappy)
        val first = drawing.of(both)
        val sent = asked.size
        asked.clear()
        val again = lines(engine()).of(both)

        first shouldBe listOf("Where", null)
        drawing.missing.mapValues { it.value?.code } shouldBe
            mapOf("Not here either" to TranslationResult.ErrorCode.BAD_ANSWER)
        sent shouldBe requests
        again shouldBe listOf("Where", "Not h")
        asked shouldBe listOf(listOf("Not here either"))
    }

    // One line spoils every request it is in. Each Retry is a draw of its own; an innocent line comes back shorter once
    // it goes alone, and the bad one is given up on after two requests of its own, three in all
    @ParameterizedTest(name = "{0}")
    @CsvSource("DECLINED", "BAD_ANSWER")
    fun `a line that went out with a refused one is asked again alone, never settled for the other's sake`(
        code: TranslationResult.ErrorCode,
    ) = runTest {
        val bad = "Not here either"
        val spoiled = object : TranslationEngine by engine(charges = true) {
            override suspend fun translate(request: TranslationRequest): TranslationResult {
                asked += request.texts
                if (bad in request.texts) return TranslationResult.Error("no", code)
                return TranslationResult.Success(request.texts.map { it.take(5) })
            }
        }
        val both = listOf("Where did everyone go", bad)

        val draws = List(4) {
            asked.clear()
            val drawing = lines(spoiled)
            Triple(drawing.of(both), asked.toList(), drawing.missing.keys.toList())
        }

        val good = both.first()
        draws shouldBe listOf(
            Triple(listOf(null, null), listOf(both), both),
            Triple(listOf("Where", null), listOf(listOf(good), listOf(bad)), listOf(bad)),
            Triple(listOf("Where", null), listOf(listOf(bad)), emptyList()),
            Triple(listOf("Where", null), emptyList(), emptyList()),
        )
    }

    // Its next answer may be usable at no cost; one that charges is asked for it once a run
    @ParameterizedTest(name = "engine charges {0}: asked again {1}")
    @CsvSource("true, false", "false, true")
    fun `a line refused for one page of a run is asked for another by a free engine alone`(
        charges: Boolean,
        again: Boolean,
    ) = runTest {
        val refusing = object : TranslationEngine by engine(charges) {
            override suspend fun translate(request: TranslationRequest): TranslationResult {
                asked += request.texts
                return TranslationResult.Error("no", TranslationResult.ErrorCode.DECLINED)
            }
        }
        val gate = SpendGate({ true }, record = Tap()) { true }
        fun drawing() = ShorterLines(refusing, "en", storage.session(), gate, paid, IMAGE_CHAPTER, Long.MAX_VALUE)
        val line = "Where did everyone go"
        val _ = drawing().of(listOf(line))
        asked.clear()

        val next = drawing()
        val _ = next.of(listOf(line))

        asked.isNotEmpty() shouldBe again
        // Settled by a free engine's second refusal alone; one not asked again says why its page is short
        next.missing.mapValues { it.value?.code } shouldBe
            if (again) emptyMap() else mapOf(line to TranslationResult.ErrorCode.DECLINED)
    }

    // Given Translate again, later than every answer so far whatever the clock says
    private suspend fun renewed() {
        val _ = storage.renew(listOf(IMAGE_CHAPTER), "en") {}
        cache.renewed.replaceAll { _, _ -> Long.MAX_VALUE }
    }

    @Test
    fun `a line lettered before Translate again is answered by what was kept then, others are not`() = runTest {
        val said = listOf("Where did everyone go", "Not here either")
        val _ = lines(engine()).of(said)
        renewed()
        asked.clear()

        val kept = lines(engine(), keptOnly = true, carried = setOf(said[0]))

        kept.of(said) shouldBe listOf("Where", null)
        kept.missing.keys shouldBe setOf(said[1])
        asked shouldBe emptyList()
        lines(engine(), carried = setOf(said[0])).of(said) shouldBe listOf("Where", "Not h")
        asked shouldBe listOf(listOf(said[1]))
    }

    // A second refusal alone settles a line, so forgetting the first would pay for a third request
    @ParameterizedTest(name = "carried {0}: asked {1} times")
    @CsvSource("true, 1", "false, 2")
    fun `a line lettered before Translate again keeps the refusal paid for then`(isCarried: Boolean, times: Int) =
        runTest {
            val refusing = object : TranslationEngine by engine(charges = true) {
                override suspend fun translate(request: TranslationRequest): TranslationResult {
                    asked += request.texts
                    return TranslationResult.Error("no", TranslationResult.ErrorCode.DECLINED)
                }
            }
            val line = "Where did everyone go"
            suspend fun draw(carried: Set<String>) = ShorterLines(
                refusing,
                "en",
                storage.session(),
                SpendGate({ true }) { true },
                paid,
                IMAGE_CHAPTER,
                Long.MAX_VALUE,
                carried,
            ).of(listOf(line))
            val _ = draw(emptySet())
            renewed()
            asked.clear()

            repeat(3) { val _ = draw(if (isCarried) setOf(line) else emptySet()) }

            asked.size shouldBe times
        }

    @Test
    fun `a line refused earlier in a run is read back once another run was answered`() = runTest {
        val line = "Where did everyone go"
        val gate = SpendGate({ true }, record = Tap()) { true }
        val refusing = object : TranslationEngine by engine(charges = true) {
            override suspend fun translate(request: TranslationRequest) =
                TranslationResult.Error("no", TranslationResult.ErrorCode.DECLINED)
        }
        fun drawing(of: TranslationEngine) = ShorterLines(
            of,
            "en",
            storage.session(),
            gate,
            paid,
            IMAGE_CHAPTER,
            Long.MAX_VALUE,
        )
        drawing(refusing).of(listOf(line))
        val kept = lines(engine(charges = true)).of(listOf(line))

        val again = drawing(refusing)

        (kept to again.of(listOf(line))) shouldBe (listOf("Where") to listOf("Where"))
        again.missing shouldBe emptyMap()
    }

    // Else a reader opened again would ask it again under the same tap, never settling it
    @Test
    fun `a refusal nothing could note ends the tap`() = runTest {
        cache.full = true
        val refusing = object : TranslationEngine by engine(charges = true) {
            override suspend fun translate(request: TranslationRequest) =
                TranslationResult.Error("no", TranslationResult.ErrorCode.DECLINED)
        }
        var told = false
        val gate = SpendGate({ true }, unstored = { told = true }) { true }

        val _ = ShorterLines(refusing, "en", storage.session(), gate, paid, IMAGE_CHAPTER, Long.MAX_VALUE)
            .of(listOf("Where did everyone go"))

        told shouldBe true
    }

    // Asked alone, each line is a request of its own, so a limit met on one leaves the rest unasked
    @Test
    fun `a limit met on one line asked alone ends the draw, the rest still to be asked`() = runTest {
        var code = TranslationResult.ErrorCode.DECLINED
        val refusing = object : TranslationEngine by engine(charges = true) {
            override suspend fun translate(request: TranslationRequest): TranslationResult {
                asked += request.texts
                return TranslationResult.Error("no", code)
            }
        }
        val both = listOf("Where did everyone go", "Not here either")
        val _ = lines(refusing).of(both)
        code = TranslationResult.ErrorCode.RATE_LIMITED

        val drawing = lines(refusing)
        val _ = drawing.of(both)

        asked shouldBe listOf(both, both.take(1))
        drawing.missing.mapValues { it.value?.code } shouldBe both.associateWith { code }
    }

    // Two pages drawing at once, as two runs of one chapter do, meet the same cramped line
    @Test
    fun `a line out with the engine for one draw is waited for by another, not paid for twice`() = runTest {
        val answer = CompletableDeferred<Unit>()
        val held = object : TranslationEngine by engine() {
            override suspend fun translate(request: TranslationRequest): TranslationResult {
                asked += request.texts
                answer.await()
                return TranslationResult.Success(request.texts.map { it.take(5) })
            }
        }
        val first = async { lines(held).of(listOf("Where did everyone go")) }
        runCurrent()
        val second = async { lines(held).of(listOf("Where did everyone go")) }
        runCurrent()

        answer.complete(Unit)

        listOf(first.await(), second.await()) shouldBe listOf(listOf("Where"), listOf("Where"))
        asked.size shouldBe 1
    }
}
