package reikai.translate

import reikai.domain.library.StoredType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The taps made in a reader or on read aloud, one a chapter, and when each was over: its chapter was translated whole,
 * whoever ran it, or its translation was deleted, by Clear translations or a chapter's Delete translation. Both are on
 * one clock and compared rather than announced, so a tap made while a delete runs is never taken for one made before
 * it. Translate again ends none. Kept while the app runs and never saved, so a chapter left halfway carries on in the
 * next reader that opens it. One tap can count for chapters to come too, which is saved ([SeriesTaps]).
 */
class TranslationTaps(private val series: SeriesTaps = SeriesTaps(SeriesTapStore.Unsaved)) {
    private val clock = AtomicLong()

    @Volatile private var allOver = 0L
    private val over = ConcurrentHashMap<ChapterKey, Long>()

    // Each tap by when it was made
    private val asked = ConcurrentHashMap<ChapterKey, Pair<TapAsk, Long>>()

    /** The moment of a tap, later than every end already begun. */
    fun now(): Long = clock.get()

    /** Every tap so far is over, the queue's included. */
    fun allOver() {
        allOver = clock.incrementAndGet()
        series.clear()
    }

    /** Every tap so far on one of [chapters] is over. */
    fun over(chapters: Collection<ChapterKey>) {
        val at = clock.incrementAndGet()
        chapters.forEach { over[it] = at }
        chapters.groupBy({ it.type }, { it.chapterId }).forEach(series::over)
    }

    /** Whether what was agreed to for [chapter] by [moment] ([now]) is over. */
    fun isOverSince(chapter: ChapterKey, moment: Long): Boolean = maxOf(allOver, over[chapter] ?: 0) > moment

    fun ask(chapter: ChapterKey, payees: Payees) {
        asked[chapter] = TapAsk(payees) to now()
    }

    /**
     * One tap on [chapter] that counts for [more] of [series] after it as well ([SeriesTaps.agree]); false where that
     * could not be saved, when it is a tap on [chapter] alone.
     */
    fun askAhead(chapter: TranslatedChapter, series: Set<String>, payees: Payees, more: Int): Boolean {
        val tap = this.series.agree(chapter, series, payees, more)
        asked[chapter.key] = TapAsk(payees, tap ?: Tap()) to now()
        return tap != null
    }

    /** Whether an earlier tap may count for [chapter] ([SeriesTaps.mayTake]). */
    fun mayCount(chapter: ChapterKey) = series.mayTake(chapter.type, chapter.chapterId)

    /**
     * Whether an earlier tap on its series counts for [chapter], which it is then asked under ([SeriesTaps.take]). One
     * already asked under a tap that stands was sent all that tap pays for, so none is spent on it again.
     */
    @Synchronized
    fun count(chapter: TranslatedChapter, payees: Payees?): Boolean {
        if (payees == null || standing(chapter.key)?.payees == payees) return false
        val tap = series.take(chapter, payees) ?: return false
        asked[chapter.key] = TapAsk(payees, tap) to now()
        return true
    }

    /** Reads the taps saved for chapters to come, ending those of [type] that agreed to others than [payees]. */
    fun restore(type: StoredType, payees: Payees?) = series.endOthers(type, payees)

    /** How many more chapters of [series] a tap counts for. */
    fun left(type: StoredType, series: String) = this.series.left(type, series)

    /**
     * Ends the tap that counts for chapters of [series] to come, and what it pays for each it reached but the one
     * [onScreen], so nothing more is sent for one made ready ahead; one the user tapped itself keeps that tap.
     */
    @Synchronized
    fun stop(type: StoredType, series: String, onScreen: Long?) {
        this.series.stop(type, series).forEach { id ->
            if (id == onScreen) return@forEach
            asked.computeIfPresent(ChapterKey(type, id)) { _, was -> was.takeIf { it.first.tap.tappedAt != null } }
        }
    }

    /** Takes back the tap on [chapter], for want of what it paid for; only another pays anew. */
    fun withdraw(chapter: ChapterKey) {
        asked -= chapter
    }

    /** What a tap made for chapters to come paid for of [chapter] is gone, so it gives it no other; off the main thread. */
    fun endAhead(chapter: ChapterKey) = series.over(chapter.type, setOf(chapter.chapterId))

    /** The tap on [chapter], null once it is over. */
    fun standing(
        chapter: ChapterKey,
    ): TapAsk? = asked[chapter]?.takeUnless { (_, at) -> isOverSince(chapter, at) }?.first
}
