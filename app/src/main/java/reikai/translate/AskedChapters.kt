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
 * holds it ([queued], [TranslationQueue.asked]); the reader reads the queue's asks, never the reverse.
 */
class AskedChapters(
    private val type: StoredType,
    private val queued: StateFlow<Map<ChapterKey, Payees>>,
    /** The engines that would charge for a chapter of [type] now, null when none would. */
    private val payees: () -> Payees?,
) {
    private val asked = ConcurrentHashMap<Long, Pair<Payees, Tap>>()

    // The tap each of the queue's asks is, as this reader runs a chapter under it
    private val queuedTaps = ConcurrentHashMap<Long, Pair<Payees, Tap>>()

    // A tap while nothing charges agrees to no engine, and leaves one agreed to before as it was
    fun ask(chapterId: Long) {
        payees()?.let { asked[chapterId] = it to Tap() }
    }

    /** Whether [chapterId] may be sent to the engine: always while nothing charges, else only to the one agreed to. */
    fun mayTranslate(chapterId: Long, needed: Payees?) =
        pays(asked[chapterId], needed) || pays(queuedAsk(chapterId), needed)

    // Whether [ask] covers a run started now: one that paid for what nothing could keep pays for no other
    private fun pays(ask: Pair<Payees, Tap>?, needed: Payees?) = TranslationPlanning.covers(ask?.first, needed) &&
        (needed == null || ask?.second?.unstored != true)

    private fun queuedAsk(chapterId: Long): Pair<Payees, Tap>? {
        val payees = queued.value[ChapterKey(type, chapterId)] ?: return null
        return queuedTaps.compute(chapterId) { _, held -> held?.takeIf { it.first == payees } ?: (payees to Tap()) }
    }

    /**
     * What a run of [chapterId] may spend: nothing beyond what is kept while [needed] is not agreed to now, else the
     * engines this reader's taps and the queue's agreed to, read again at each request.
     */
    fun consent(chapterId: Long, needed: Payees?): Consent {
        val own = { asked[chapterId]?.first }
        val queue = { queued.value[ChapterKey(type, chapterId)] }
        val tapped = asked[chapterId]
        val asQueued = queuedAsk(chapterId)
        // The ask that covered the plan, read again at each request; two asks are never added up into one
        return when {
            pays(tapped, needed) -> Consent.Agreed(tapped?.second, own)
            pays(asQueued, needed) -> Consent.Agreed(asQueued?.second, queue)
            else -> Consent.KeptOnly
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
