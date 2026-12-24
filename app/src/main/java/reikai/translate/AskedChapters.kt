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
    private val queued: StateFlow<Map<ChapterKey, TapAsk>>,
    /** The engines that would charge for a chapter of [type] now, null when none would. */
    private val payees: () -> Payees?,
    private val deletions: TranslationDeletions,
) {
    // Each own tap by when it was made
    private val asked = ConcurrentHashMap<Long, Pair<TapAsk, Long>>()

    // A tap while nothing charges agrees to no engine, and leaves one agreed to before as it was. [agreed] is what an ask
    // that named engines was made with, since they may have changed while it waited
    fun ask(chapterId: Long, agreed: Payees? = payees()) {
        agreed?.let { asked[chapterId] = TapAsk(it) to deletions.now() }
    }

    /** Takes back this reader's own tap on [chapterId], whose translation it paid for is gone; only another pays anew. */
    fun withdraw(chapterId: Long) {
        asked -= chapterId
    }

    /** Whether [chapterId] may be sent to the engine: always while nothing charges, else only to the one agreed to. */
    fun mayTranslate(chapterId: Long, needed: Payees?) =
        pays(standing(chapterId), needed) || pays(queued.value[ChapterKey(type, chapterId)], needed)

    // Whether [ask] covers a run started now: one that paid for what nothing could keep pays for no other
    private fun pays(ask: TapAsk?, needed: Payees?) = TranslationPlanning.covers(ask?.payees, needed) &&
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
        fun under(tap: Tap?, ask: () -> TapAsk?) = Consent.Agreed(tap) {
            ask()?.payees.takeUnless { tap?.unstored == true || deletions.isDeletedSince(key, planned) }
        }
        val own = standing(chapterId)
        val queue = queued.value[key]
        // The ask that covered the plan, read again at each request; two asks are never added up into one
        return when {
            needed != null && deletions.isDeletedSince(key, planned) -> Consent.KeptOnly
            pays(own, needed) -> under(own?.tap) { standing(chapterId) }
            pays(queue, needed) -> under(queue?.tap) { queued.value[key] }
            else -> Consent.KeptOnly
        }
    }

    // This reader's own tap on [chapterId], null once the translation it paid for was deleted
    private fun standing(chapterId: Long): TapAsk? = asked[chapterId]
        ?.takeUnless { (_, at) -> deletions.isDeletedSince(ChapterKey(type, chapterId), at) }?.first

    /** Each chapter a tap queued, or agreed anew for, since this was collected, for a reader to plan it again. */
    val queuedAsks: Flow<Long> = flow {
        var before = own(queued.value)
        queued.collect { all ->
            val now = own(all)
            now.filter { (id, ask) -> before[id] != ask }.keys.forEach { emit(it) }
            before = now
        }
    }

    private fun own(asks: Map<ChapterKey, TapAsk>) =
        asks.filterKeys { it.type == type }.mapKeys { (key, _) -> key.chapterId }
}
