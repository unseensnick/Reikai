package reikai.translate

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import reikai.domain.library.StoredType
import java.util.concurrent.ConcurrentHashMap

/**
 * The chapters of [type] a reader may pay to translate, for manga and novels alike, each on the engine a tap agreed
 * to: an engine that charges per use translates only those, never on open, ahead or in the background, and a tap on
 * one engine is no permission to pay another. A tap is this reader's own this session, recorded for the engine
 * [billing] names then, or one that queued the chapter while the queue still holds it ([queued],
 * [TranslationQueue.asked]); the reader reads the queue's asks, never the reverse.
 */
class AskedChapters(
    private val type: StoredType,
    private val queued: StateFlow<Map<ChapterKey, String>>,
    /** The engine that would charge for a chapter of [type] now, by name, null when none would. */
    private val billing: () -> String?,
) {
    private val asked = ConcurrentHashMap<Long, String>()

    // A tap while nothing charges agrees to no engine, and leaves one agreed to before as it was
    fun ask(chapterId: Long) {
        billing()?.let { asked[chapterId] = it }
    }

    /** Whether [chapterId] may be sent to the engine: always while nothing charges, else only to the one agreed to. */
    fun mayTranslate(chapterId: Long, billing: String?) = TranslationPlanning.covers(asked[chapterId], billing) ||
        TranslationPlanning.covers(queued.value[ChapterKey(type, chapterId)], billing)

    /**
     * What a run of [chapterId] may spend: nothing beyond what is kept while [billing] is not agreed to now, else the
     * engines this reader's taps and the queue's agreed to, read again at each request.
     */
    fun consent(chapterId: Long, billing: String?): Consent {
        val own = { asked[chapterId] }
        val queue = { queued.value[ChapterKey(type, chapterId)] }
        // The ask that covered the plan, read again at each request; two asks are never added up into one
        return when {
            TranslationPlanning.covers(own(), billing) -> Consent.Agreed(own)
            TranslationPlanning.covers(queue(), billing) -> Consent.Agreed(queue)
            else -> Consent.KeptOnly
        }
    }

    /** Each chapter a tap queued, or agreed anew for, since this was collected, for a reader to plan it again. */
    val queuedAsks: Flow<Long> = flow {
        var before = own(queued.value)
        queued.collect { all ->
            val now = own(all)
            now.filter { (id, engine) -> before[id] != engine }.keys.forEach { emit(it) }
            before = now
        }
    }

    private fun own(asks: Map<ChapterKey, String>) =
        asks.filterKeys { it.type == type }.mapKeys { (key, _) -> key.chapterId }
}
