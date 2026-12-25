package reikai.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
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
        val queued = MutableStateFlow(emptyMap<ChapterKey, TapAsk>())
        val chapters = AskedChapters(StoredType.MANGA, queued, { askedOn?.let(::Payees) }, TranslationTaps())
        when (askedBy) {
            "the reader" -> chapters.ask(askedFor)
            "the queue" -> queued.value = mapOf(ChapterKey(type, askedFor) to TapAsk(Payees(askedOn!!)))
        }

        chapters.mayTranslate(7, billing?.let(::Payees)) shouldBe translates
    }

    // What one tap already asked is remembered by it, so its runs must share it and another tap must not
    @Test
    fun `every run under one tap is that tap's, and another tap's its own`() {
        val chapters =
            AskedChapters(StoredType.MANGA, MutableStateFlow(emptyMap()), { Payees("Claude") }, TranslationTaps())
        fun tap() = (chapters.consent(7, Payees("Claude")) as Consent.Agreed).tap

        chapters.ask(7)
        val runs = List(2) { tap() }
        chapters.ask(7)

        (runs + tap()).distinct().size shouldBe 2
        runs.distinct().size shouldBe 1
    }

    // Left halfway, it carries on where it was asked for, in whichever of the two shows it next
    @ParameterizedTest(name = "opened next by {0}: translates {1}")
    @CsvSource("NOVELS, true", "MANGA, false")
    fun `a chapter tapped in one reader is asked for in the next that opens it`(type: StoredType, asked: Boolean) {
        val taps = TranslationTaps()
        fun reader(of: StoredType) = AskedChapters(of, MutableStateFlow(emptyMap()), { Payees("Claude") }, taps)

        reader(StoredType.NOVELS).ask(7)

        reader(type).mayTranslate(7, Payees("Claude")) shouldBe asked
    }

    // Chapter 8, after a tap on 7 that counts for two more. Asked under a tap that stands, it was sent all a tap pays for
    @ParameterizedTest(name = "recorded whole {0}, tapped before on {1}: counted {2}")
    @CsvSource("false, , true", "true, , false", "false, Claude, false", "false, DeepL, true")
    fun `a chapter reached is counted unless it is whole or was asked for already`(
        whole: Boolean,
        before: String?,
        counted: Boolean,
    ) = runTest {
        val taps = TranslationTaps()
        var payees = Payees(before.orEmpty())
        val chapters = AskedChapters(StoredType.MANGA, MutableStateFlow(emptyMap()), { payees }, taps)
        val series = TranslatedSeries.manga(1, 2, "/s")
        if (before != null) chapters.ask(8)
        payees = Payees("Claude")
        chapters.askAhead(series.chapter(7, "Seven", "/7"), setOf(series.address), payees, more = 2)

        val reached = chapters.reached(series.chapter(8, "Eight", "/8")) { whole }

        (reached to chapters.mayTranslate(8, payees)) shouldBe (counted to (counted || before == "Claude"))
    }

    @ParameterizedTest(name = "saved {0}: {1} left")
    @CsvSource("true, 2", "false, 0")
    fun `a tap for more chapters that could not be saved says so, and is for its own chapter alone`(
        saves: Boolean,
        left: Int,
    ) = runTest {
        val store = object : SeriesTapStore {
            override fun load() = emptyList<SeriesTap>()
            override fun save(taps: List<SeriesTap>) = saves
        }
        val payees = Payees("Claude")
        val taps = TranslationTaps(SeriesTaps(store))
        val chapters = AskedChapters(StoredType.MANGA, MutableStateFlow(emptyMap()), { payees }, taps)
        val series = TranslatedSeries.manga(1, 2, "/s")

        chapters.askAhead(series.chapter(7, "Seven", "/7"), setOf(series.address), payees, more = 2) shouldBe saves

        chapters.mayTranslate(7, payees) shouldBe true
        chapters.left(series.address).first() shouldBe left
    }

    // The one on screen goes on to its end, and one the user tapped is no chapter to come
    @ParameterizedTest(name = "on screen: {0}, tapped itself since: {1}, may be paid for after: {2}")
    @CsvSource("7, false, false", "8, false, true", "7, true, true")
    fun `Stop ends the tap of a chapter made ready that is not on screen`(
        onScreen: Long,
        tapped: Boolean,
        goesOn: Boolean,
    ) = runTest {
        val payees = Payees("Claude")
        val chapters = AskedChapters(StoredType.MANGA, MutableStateFlow(emptyMap()), { payees }, TranslationTaps())
        val series = TranslatedSeries.manga(1, 2, "/s")
        chapters.askAhead(series.chapter(7, "Seven", "/7"), setOf(series.address), payees, more = 2)
        chapters.reached(series.chapter(8, "Eight", "/8")) { false } shouldBe true
        if (tapped) chapters.ask(8)

        chapters.stop(series.address, onScreen)

        chapters.mayTranslate(8, payees) shouldBe goesOn
        chapters.mayTranslate(7, payees) shouldBe true
    }

    @Test
    fun `Stop leaves a chapter another series' tap counted`() = runTest {
        val payees = Payees("Claude")
        val chapters = AskedChapters(StoredType.MANGA, MutableStateFlow(emptyMap()), { payees }, TranslationTaps())
        val series = TranslatedSeries.manga(1, 2, "/s")
        val other = TranslatedSeries.manga(2, 2, "/other")
        chapters.askAhead(other.chapter(7, "Seven", "/7"), setOf(other.address), payees, more = 2)
        chapters.reached(other.chapter(8, "Eight", "/8")) { false } shouldBe true

        chapters.stop(series.address, onScreen = null)

        chapters.mayTranslate(8, payees) shouldBe true
    }

    // Off, nothing is asked at all, which is no other engine
    @ParameterizedTest(name = "\"{0}\" charges: {1} left")
    @CsvSource("Claude, 2", "DeepL, 0", "'', 2")
    fun `a tap for chapters to come ends with its engine, not while translation is off`(charges: String, left: Int) =
        runTest {
            var payees = Payees("Claude")
            val chapters =
                AskedChapters(StoredType.MANGA, MutableStateFlow(emptyMap()), { payees }, TranslationTaps())
            val series = TranslatedSeries.manga(1, 2, "/s")
            chapters.askAhead(series.chapter(7, "Seven", "/7"), setOf(series.address), payees, more = 2)

            payees = Payees(charges)
            chapters.restore()

            chapters.left(series.address).first() shouldBe left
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
    ) {
        val queued = MutableStateFlow(emptyMap<ChapterKey, TapAsk>())
        fun reader() = AskedChapters(StoredType.MANGA, queued, { Payees("Claude") }, TranslationTaps())
        var chapters = reader()
        fun ask(by: String) {
            if (by == "both" || by == "the reader") chapters.ask(7)
            when (by) {
                "both", "the queue" -> queued.value = mapOf(ChapterKey(StoredType.MANGA, 7) to TapAsk(Payees("Claude")))
                "the queue on Claude + DeepL" ->
                    queued.value = mapOf(ChapterKey(StoredType.MANGA, 7) to TapAsk(Payees("Claude + DeepL")))
            }
        }
        ask(first)
        // Each tap ends by its first such run: two asks at most, where one never ending would go on for good
        val runs = generateSequence { chapters.consent(7, Payees("Claude")) as? Consent.Agreed }
            .onEach { it.tap!!.unstored = true }
            .take(3)
            .toList()
        // Nor does what was out under it ask for more
        runs.map { it.engines() } shouldBe List(if (first == "both") 2 else 1) { null }

        // The queue's tap is one for every reader, so opening the chapter in another is no way round it
        if (first == "the queue") chapters = reader()
        ask(then)

        val needed = charges?.let(::Payees)
        chapters.mayTranslate(7, needed) shouldBe translates
        (chapters.consent(7, needed) is Consent.Agreed) shouldBe translates
    }

    // The run out goes by the same rule, and a later tap pays for a run of its own, never for that one
    @ParameterizedTest(name = "{0} deleted {1} the tap: it still pays {2}")
    @CsvSource(
        "everything, after, false",
        "the chapter, after, false",
        "the chapter among others, after, false",
        "another chapter, after, true",
        "a novel's chapter of its number, after, true",
        "everything, before, true",
        "the chapter, before, true",
    )
    fun `deleting a chapter's translation ends the tap that paid for it and the run out under it, not a later tap`(
        what: String,
        moment: String,
        mayPay: Boolean,
    ) {
        val taps = TranslationTaps()
        val chapters = AskedChapters(StoredType.MANGA, MutableStateFlow(emptyMap()), { Payees("Claude") }, taps)
        val claude = Payees("Claude")
        val key = ChapterKey(StoredType.MANGA, 7)
        val delete = {
            when (what) {
                "everything" -> taps.allOver()
                "the chapter" -> taps.over(listOf(key))
                "the chapter among others" -> taps.over(listOf(key.copy(chapterId = 6), key))
                "another chapter" -> taps.over(listOf(key.copy(chapterId = 6)))
                else -> taps.over(listOf(key.copy(type = StoredType.NOVELS)))
            }
        }
        if (moment == "before") delete()
        chapters.ask(7)
        val out = chapters.consent(7, claude) as Consent.Agreed
        if (moment == "after") delete()

        chapters.mayTranslate(7, claude) shouldBe mayPay
        (chapters.consent(7, claude) is Consent.Agreed) shouldBe mayPay
        chapters.ask(7)
        chapters.mayTranslate(7, claude) shouldBe true
        out.engines() shouldBe claude.takeIf { mayPay }
    }

    // As a manga run asks for its consent only once its pages have loaded
    @ParameterizedTest(name = "tapped again in {0}")
    @ValueSource(strings = ["the reader", "the queue"])
    fun `a run planned before its translation was deleted is not paid for by a tap made since`(askedBy: String) {
        val key = ChapterKey(StoredType.MANGA, 7)
        val claude = Payees("Claude")
        val queued = MutableStateFlow(emptyMap<ChapterKey, TapAsk>())
        val taps = TranslationTaps()
        val chapters = AskedChapters(StoredType.MANGA, queued, { claude }, taps)
        val planned = chapters.now()
        taps.over(listOf(key))
        if (askedBy == "the queue") queued.value = mapOf(key to TapAsk(claude)) else chapters.ask(7)
        val since = chapters.consent(7, claude) as Consent.Agreed

        chapters.consent(7, claude, planned) shouldBe Consent.KeptOnly
        since.engines() shouldBe claude
        taps.allOver()
        since.engines() shouldBe null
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
        val queued = MutableStateFlow(mapOf(ChapterKey(StoredType.MANGA, 7) to TapAsk(Payees("DeepL"))))
        val chapters = AskedChapters(StoredType.MANGA, queued, { Payees("Claude") }, TranslationTaps())
        chapters.ask(7)

        val consent = chapters.consent(7, Payees(atStart))

        TranslationPlanning.covers((consent as? Consent.Agreed)?.engines?.invoke(), Payees(now)) shouldBe mayPay
    }
}
