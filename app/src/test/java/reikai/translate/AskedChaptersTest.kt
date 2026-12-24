package reikai.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.library.StoredType

/**
 * An engine that charges per use translates only a manga chapter asked for on that engine, by a tap in the reader or
 * one that queued it; a free one translates any, and a tap while nothing charged agrees to no engine.
 */
class AskedChaptersTest {

    @ParameterizedTest(name = "{0} bills, asked by {1} on {2} for {3} chapter {4}: manga chapter 7 translates {5}")
    @CsvSource(
        ", nobody, , MANGA, 7, true",
        "Claude, nobody, , MANGA, 7, false",
        "Claude, the reader, Claude, MANGA, 8, false",
        "Claude, the reader, Claude, MANGA, 7, true",
        "Claude, the reader, DeepL, MANGA, 7, false",
        "Claude, the reader, , MANGA, 7, false",
        "Claude, the queue, Claude, MANGA, 7, true",
        "Claude, the queue, DeepL, MANGA, 7, false",
        "Claude, the queue, Claude, NOVELS, 7, false",
        "Claude, the reader, Claude + DeepL, MANGA, 7, true",
    )
    fun `a chapter is translated by a free engine, and by one that charges once asked for on it`(
        billing: String?,
        askedBy: String,
        askedOn: String?,
        type: StoredType,
        askedFor: Long,
        translates: Boolean,
    ) {
        val queued = MutableStateFlow(emptyMap<ChapterKey, Payees>())
        val chapters = AskedChapters(StoredType.MANGA, queued) { askedOn?.let(::Payees) }
        when (askedBy) {
            "the reader" -> chapters.ask(askedFor)
            "the queue" -> queued.value = mapOf(ChapterKey(type, askedFor) to Payees(askedOn!!))
        }

        chapters.mayTranslate(7, billing?.let(::Payees)) shouldBe translates
    }

    // What one tap already asked is remembered by it, so its runs must share it and another tap must not
    @Test
    fun `every run under one tap is that tap's, and another tap's its own`() {
        val chapters = AskedChapters(StoredType.MANGA, MutableStateFlow(emptyMap())) { Payees("Claude") }
        fun tap() = (chapters.consent(7, Payees("Claude")) as Consent.Agreed).tap

        chapters.ask(7)
        val runs = List(2) { tap() }
        chapters.ask(7)

        (runs + tap()).distinct().size shouldBe 2
        runs.distinct().size shouldBe 1
    }

    // The run under it paid for an answer nothing could keep: again under the same tap, it would pay for it again
    @ParameterizedTest(name = "asked by {0} and by {1}, {2} charges now: translates {3}")
    @CsvSource(
        "the reader, nobody, Claude, false",
        "the reader, nobody, , true",
        "both, nobody, Claude, false",
        "both, nobody, , true",
        "the reader, the reader, Claude, true",
        "the reader, the queue, Claude, true",
        "the queue, nobody, Claude, false",
        "the queue, nobody, , true",
        "the queue, the queue on Claude + DeepL, Claude, true",
        "the queue, the queue, Claude, true",
        "the queue, the reader, Claude, true",
    )
    fun `a tap whose answer nothing could keep pays for no other run`(
        first: String,
        then: String,
        charges: String?,
        translates: Boolean,
    ) = runTest {
        val queued = MutableStateFlow(emptyMap<ChapterKey, Payees>())
        val chapters = AskedChapters(StoredType.MANGA, queued) { Payees("Claude") }
        val following = launch { chapters.queuedAsks.collect {} }
        fun ask(by: String) {
            if (by == "both" || by == "the reader") chapters.ask(7)
            when (by) {
                "both", "the queue" -> queued.value = mapOf(ChapterKey(StoredType.MANGA, 7) to Payees("Claude"))
                "the queue on Claude + DeepL" ->
                    queued.value = mapOf(ChapterKey(StoredType.MANGA, 7) to Payees("Claude + DeepL"))
            }
        }
        runCurrent()
        ask(first)
        runCurrent()
        generateSequence { chapters.consent(7, Payees("Claude")) as? Consent.Agreed }
            .forEach { it.tap!!.unstored = true }

        // Queued again once the queue is done with it
        if (then == first) queued.value = emptyMap()
        runCurrent()
        ask(then)
        runCurrent()

        val needed = charges?.let(::Payees)
        chapters.mayTranslate(7, needed) shouldBe translates
        (chapters.consent(7, needed) is Consent.Agreed) shouldBe translates
        following.cancel()
    }

    // The reader agreed to Claude, the queue to DeepL; the plan billed Claude, then DeepL starts charging too
    @ParameterizedTest(name = "billed {0} at start, now {1}: may pay {2}")
    @CsvSource(
        "Claude, Claude, true",
        "Claude, Claude + DeepL, false",
        "DeepL, DeepL, true",
        "Claude + DeepL, Claude, false",
    )
    fun `a run is held to the one ask that covered its plan, never two asks added up`(
        atStart: String,
        now: String,
        mayPay: Boolean,
    ) {
        val queued = MutableStateFlow(mapOf(ChapterKey(StoredType.MANGA, 7) to Payees("DeepL")))
        val chapters = AskedChapters(StoredType.MANGA, queued) { Payees("Claude") }
        chapters.ask(7)

        val consent = chapters.consent(7, Payees(atStart))

        TranslationPlanning.covers((consent as? Consent.Agreed)?.engines?.invoke(), Payees(now)) shouldBe mayPay
    }
}
