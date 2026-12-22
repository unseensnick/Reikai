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
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.TranslationCacheRepository
import reikai.translate.PaidRequests
import reikai.translate.SpendGate
import reikai.translate.Stopped
import reikai.translate.TranslationStorage
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult

class ShorterLinesTest {

    private class Cache : TranslationCacheRepository {
        val rows = mutableMapOf<String, String>()
        override suspend fun get(keys: Collection<String>) = rows.filterKeys { it in keys }
        override suspend fun get(keys: Collection<String>, chapter: CachedChapter) = get(keys)
        override suspend fun put(entries: Map<String, String>, chapter: CachedChapter?) = rows.putAll(entries)
        override suspend fun forget(
            keys: Collection<String>,
            chapters: Collection<CachedChapter>,
            series: Collection<Pair<StoredType, Long>>,
        ) {
            val _ = rows.keys.removeAll(keys.toSet())
        }
        override suspend fun clear() = rows.clear()
    }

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

    private val storage = TranslationStorage(Cache(), mockk(relaxed = true), NoPendingCarries)
    private val paid = PaidRequests()

    private fun lines(
        engine: TranslationEngine,
        agreed: Boolean = true,
        open: Boolean = true,
        keptOnly: Boolean = false,
        stamp: Long = Long.MAX_VALUE,
    ) = ShorterLines(
        engine,
        "en",
        storage.session(),
        SpendGate({ open }, keptOnly) { agreed },
        paid,
        IMAGE_CHAPTER,
        stamp,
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

    /** How a call for two cramped lines, one request each, of an engine that charges, comes to an end. */
    enum class End(val requests: Int, val lines: String) {
        NEVER_AGREED(0, "refused|refused"),
        AGREEMENT_WITHDRAWN_AFTER_THE_FIRST(1, "Where|refused"),
        SETTINGS_CHANGED_DURING_THE_FIRST(1, "stopped"),
    }

    // Nobody agreeing to pay leaves a line to wait for Translate, as a kept-only draw does, never kept cramped for good;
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

        val shorter = runCatching {
            ShorterLines(charging, "en", storage.session(), gate, paid, IMAGE_CHAPTER, Long.MAX_VALUE).of(both)
        }

        asked.size shouldBe end.requests
        val lines = shorter.getOrNull()?.joinToString("|") { it?.replace(ShorterLines.REFUSED, "refused").toString() }
        (lines ?: "stopped".takeIf { shorter.exceptionOrNull() is Stopped }) shouldBe end.lines
    }

    /** A page redrawn from what is kept fails here, so it stays as it was rather than be kept with the line cramped. */
    @ParameterizedTest(name = "engine charges {0}")
    @CsvSource("true", "false")
    fun `drawing only from what is kept, no engine is asked and a line kept shorter is still used`(
        charges: Boolean,
    ) = runTest {
        lines(engine(charges = charges)).of(listOf("Where did everyone go"))
        asked.clear()

        val shorter = lines(engine(charges = charges), agreed = false, keptOnly = true)
            .of(listOf("Where did everyone go", "Nobody is here at all"))

        shorter shouldBe listOf("Where", ShorterLines.REFUSED)
        asked shouldBe emptyList()
    }

    @Test
    fun `a failed request fails and keeps nothing, so the line is asked again`() = runTest {
        var down = true
        val engine = engine { if (down) null else "Where?" }

        val failure = shouldThrow<TranslationFailure> { lines(engine).of(listOf("Where did everyone go")) }
        down = false
        val again = lines(engine).of(listOf("Where did everyone go"))

        failure.code shouldBe TranslationResult.ErrorCode.NETWORK_ERROR
        again shouldBe listOf("Where?")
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

        val shorter = runCatching { lines(dropping).of(listOf("Where did everyone go", "Not here either")) }

        shorter.getOrNull() shouldBe listOf("Not h", "Not h").takeIf { !charges }
        asked.size shouldBe requests
    }

    /** A stop (no error) ends the draw as stopped; a later batch failing ends it with the engine's own code. */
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

        val thrown = runCatching {
            val gate = SpendGate({ open }) { true }
            ShorterLines(cutShort, "en", storage.session(), gate, paid, IMAGE_CHAPTER, Long.MAX_VALUE).of(both)
        }.exceptionOrNull()
        asked.clear()
        val again = lines(engine()).of(both)

        (thrown as? TranslationFailure)?.code shouldBe error?.code
        (thrown is Stopped) shouldBe (error == null)
        asked shouldBe listOf(listOf("Not here either"))
        again shouldBe listOf("Where", "Not h")
    }

    // A line the engine left out (after the one re-ask on a free engine, at once on one that charges) is marked so its
    // page is drawn again rather than kept cramped; the line answered is kept, so the redraw asks only the other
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

        val first = lines(gappy).of(both)
        val sent = asked.size
        asked.clear()
        val again = lines(engine()).of(both)

        first shouldBe listOf("Where", ShorterLines.UNANSWERED)
        sent shouldBe requests
        again shouldBe listOf("Where", "Not h")
        asked shouldBe listOf(listOf("Not here either"))
    }

    // Two pages in one draw, each owning one cramped line, the second left unanswered: only the page owning it fails, the
    // other is lettered with its shorter line; a refused line holds its page for Translate instead
    @ParameterizedTest(name = "second line {0}")
    @CsvSource("unanswered, TranslationFailure", "refused, KeptOnly")
    fun `only the page owning a line left without shorter English fails`(second: String, failure: String) {
        val marker = mapOf("unanswered" to ShorterLines.UNANSWERED, "refused" to ShorterLines.REFUSED).getValue(second)
        val shorts = mapOf("Where did everyone go" to "Where", "Not here either" to marker)

        val pages = listOf("Where did everyone go", "Not here either").map {
            runCatching { ShorterLines.forPage(listOf(it), shorts) }
        }

        pages.first().getOrNull() shouldBe mapOf("Where did everyone go" to "Where")
        pages.last().exceptionOrNull()?.javaClass?.simpleName shouldBe failure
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
