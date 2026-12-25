package reikai.translate

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The taps made in a reader or on read aloud, one a chapter, and when each was over: its chapter was translated whole,
 * whoever ran it, or its translation was deleted, by Clear translations or a chapter's Delete translation. Both are on
 * one clock and compared rather than announced, so a tap made while a delete runs is never taken for one made before
 * it. Translate again ends none. Kept while the app runs and never saved, so a chapter left halfway carries on in the
 * next reader that opens it.
 */
class TranslationTaps {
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
    }

    /** Every tap so far on one of [chapters] is over. */
    fun over(chapters: Collection<ChapterKey>) {
        val at = clock.incrementAndGet()
        chapters.forEach { over[it] = at }
    }

    /** Whether what was agreed to for [chapter] by [moment] ([now]) is over. */
    fun isOverSince(chapter: ChapterKey, moment: Long): Boolean = maxOf(allOver, over[chapter] ?: 0) > moment

    fun ask(chapter: ChapterKey, payees: Payees) {
        asked[chapter] = TapAsk(payees) to now()
    }

    /** Takes back the tap on [chapter], for want of what it paid for; only another pays anew. */
    fun withdraw(chapter: ChapterKey) {
        asked -= chapter
    }

    /** The tap on [chapter], null once it is over. */
    fun standing(
        chapter: ChapterKey,
    ): TapAsk? = asked[chapter]?.takeUnless { (_, at) -> isOverSince(chapter, at) }?.first
}
