package reikai.translate

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * When stored translations were last deleted, by Clear translations or a chapter's Delete translation, on one clock
 * with the taps that paid for them, which [AskedChapters] ends by it. Compared rather than announced, so a tap made
 * while a delete runs is never taken for one made before it. Translate again deletes nothing, so it is never here.
 */
class TranslationDeletions {
    private val clock = AtomicLong()

    @Volatile private var cleared = 0L
    private val deleted = ConcurrentHashMap<ChapterKey, Long>()

    /** The moment of a tap, later than every deletion already begun. */
    fun now(): Long = clock.get()

    fun allDeleted() {
        cleared = clock.incrementAndGet()
    }

    fun deleted(chapters: Collection<ChapterKey>) {
        val at = clock.incrementAndGet()
        chapters.forEach { deleted[it] = at }
    }

    /** Whether [chapter]'s translation was deleted after [moment] ([now]). */
    fun isDeletedSince(chapter: ChapterKey, moment: Long): Boolean = maxOf(cleared, deleted[chapter] ?: 0) > moment
}
