package reikai.translate

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import reikai.domain.library.StoredType
import java.util.concurrent.ConcurrentHashMap

/**
 * The chapters of [type] a reader may pay to translate, for manga and novels alike, each on the engine a tap agreed
 * to: an engine that charges per use translates only those, never on open, ahead or in the background, and a tap on
 * one engine is no permission to pay another. A tap is this reader's own this session, recorded for the engines
 * [payees] names then (each bound to its account and model), or one that queued the chapter while the queue still
 * holds it ([queued], [TranslationQueue.asked]); the reader reads the queue's asks, never the reverse. A tap pays once:
 * deleting the translation it paid for ends it ([TranslationDeletions]).
 */
class AskedChapters(
    private val type: StoredType,
    private val queued: StateFlow<Map<ChapterKey, Payees>>,
    /** The engines that would charge for a chapter of [type] now, null when none would. */
    private val payees: () -> Payees?,
    private val deletions: TranslationDeletions,
) {
    // What a tap agreed to pay, and when it was made on [deletions]' clock
    private class Ask(val payees: Payees, val at: Long, val tap: Tap = Tap())

    private val asked = ConcurrentHashMap<Long, Ask>()

    // The tap each of the queue's asks is, as this reader runs a chapter under it
    private val queuedTaps = ConcurrentHashMap<Long, Ask>()

    // A tap while nothing charges agrees to no engine, and leaves one agreed to before as it was. [agreed] is what an ask
    // that named engines was made with, since they may have changed while it waited
    fun ask(chapterId: Long, agreed: Payees? = payees()) {
        agreed?.let { asked[chapterId] = Ask(it, deletions.now()) }
    }

    /** Takes back this reader's own tap on [chapterId], whose translation it paid for is gone; only another pays anew. */
    fun withdraw(chapterId: Long) {
        asked -= chapterId
    }

    /** Whether [chapterId] may be sent to the engine: always while nothing charges, else only to the one agreed to. */
    fun mayTranslate(chapterId: Long, needed: Payees?) =
        pays(standing(chapterId), needed) || pays(queuedAsk(chapterId), needed)

    // Whether [ask] covers a run started now: one that paid for what nothing could keep pays for no other
    private fun pays(ask: Ask?, needed: Payees?) = TranslationPlanning.covers(ask?.payees, needed) &&
        (needed == null || ask?.tap?.unstored != true)

    /**
     * Whether [chapterId], shown as [status], is to be read again by itself: it only waits for Translate, and may be sent
     * now, as a tap came since or nothing charges.
     */
    fun reopens(chapterId: Long, status: TranslationStatus) =
        status.waitsForTranslate && mayTranslate(chapterId, payees())

    /** The moment a run about to be planned is bound to, for its [consent]. */
    fun now(): Long = deletions.now()

    /**
     * What a run of [chapterId] may spend: nothing beyond what is kept while [needed] is not agreed to now, else the
     * engines this reader's taps and the queue's agreed to, read again at each request. It ends for good once the
     * chapter's translation is deleted after [planned], a tap made since paying only for a run planned since, or once
     * its tap paid for an answer nothing could keep ([Tap.unstored]).
     */
    fun consent(chapterId: Long, needed: Payees?, planned: Long = now()): Consent {
        val key = ChapterKey(type, chapterId)
        fun under(tap: Tap?, payees: () -> Payees?) = Consent.Agreed(tap) {
            payees().takeUnless { tap?.unstored == true || deletions.isDeletedSince(key, planned) }
        }
        val own = standing(chapterId)
        val queue = queuedAsk(chapterId)
        // The ask that covered the plan, read again at each request; two asks are never added up into one
        return when {
            needed != null && deletions.isDeletedSince(key, planned) -> Consent.KeptOnly
            pays(own, needed) -> under(own?.tap) { standing(chapterId)?.payees }
            pays(queue, needed) -> under(queue?.tap) { queued.value[key] }
            else -> Consent.KeptOnly
        }
    }

    // This reader's own tap on [chapterId], null once the translation it paid for was deleted
    private fun standing(chapterId: Long): Ask? = asked[chapterId]?.takeUnless { isEnded(chapterId, it) }

    private fun isEnded(chapterId: Long, ask: Ask) = deletions.isDeletedSince(ChapterKey(type, chapterId), ask.at)

    private fun queuedAsk(chapterId: Long): Ask? {
        val payees = queued.value[ChapterKey(type, chapterId)] ?: return null
        return queuedTaps.compute(chapterId) { _, held ->
            held?.takeIf { it.payees == payees && !isEnded(chapterId, it) } ?: Ask(payees, deletions.now())
        }
    }

    /** Each chapter a tap queued, or agreed anew for, since this was collected, for a reader to plan it again. */
    val queuedAsks: Flow<Long> = flow {
        var before = own(queued.value)
        queued.collect { all ->
            val now = own(all)
            now.filter { (id, engine) -> before[id] != engine }.keys.forEach {
                queuedTaps -= it
                emit(it)
            }
            before = now
        }
    }

    private fun own(asks: Map<ChapterKey, Payees>) =
        asks.filterKeys { it.type == type }.mapKeys { (key, _) -> key.chapterId }
}
