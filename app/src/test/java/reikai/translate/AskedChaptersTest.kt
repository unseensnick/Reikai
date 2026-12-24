package reikai.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.MutableStateFlow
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
        val queued = MutableStateFlow(emptyMap<ChapterKey, Payees>())
        val chapters = AskedChapters(StoredType.MANGA, queued, { askedOn?.let(::Payees) }, TranslationDeletions())
        when (askedBy) {
            "the reader" -> chapters.ask(askedFor)
            "the queue" -> queued.value = mapOf(ChapterKey(type, askedFor) to Payees(askedOn!!))
        }

        chapters.mayTranslate(7, billing?.let(::Payees)) shouldBe translates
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
        val deletions = TranslationDeletions()
        val chapters = AskedChapters(StoredType.MANGA, MutableStateFlow(emptyMap()), { Payees("Claude") }, deletions)
        val claude = Payees("Claude")
        val key = ChapterKey(StoredType.MANGA, 7)
        val delete = {
            when (what) {
                "everything" -> deletions.allDeleted()
                "the chapter" -> deletions.deleted(listOf(key))
                "the chapter among others" -> deletions.deleted(listOf(key.copy(chapterId = 6), key))
                "another chapter" -> deletions.deleted(listOf(key.copy(chapterId = 6)))
                else -> deletions.deleted(listOf(key.copy(type = StoredType.NOVELS)))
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
        val queued = MutableStateFlow(emptyMap<ChapterKey, Payees>())
        val deletions = TranslationDeletions()
        val chapters = AskedChapters(StoredType.MANGA, queued, { claude }, deletions)
        val planned = chapters.now()
        deletions.deleted(listOf(key))
        if (askedBy == "the queue") queued.value = mapOf(key to claude) else chapters.ask(7)
        val since = chapters.consent(7, claude) as Consent.Agreed

        chapters.consent(7, claude, planned) shouldBe Consent.KeptOnly
        since.engines() shouldBe claude
        deletions.allDeleted()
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
        val queued = MutableStateFlow(mapOf(ChapterKey(StoredType.MANGA, 7) to Payees("DeepL")))
        val chapters = AskedChapters(StoredType.MANGA, queued, { Payees("Claude") }, TranslationDeletions())
        chapters.ask(7)

        val consent = chapters.consent(7, Payees(atStart))

        TranslationPlanning.covers((consent as? Consent.Agreed)?.engines?.invoke(), Payees(now)) shouldBe mayPay
    }
}
