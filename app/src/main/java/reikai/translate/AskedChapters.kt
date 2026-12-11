package reikai.translate

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import reikai.domain.library.StoredType
import java.util.concurrent.ConcurrentHashMap

/**
 * The chapters of [type] a reader may pay to translate, for manga and novels alike: an engine that charges per use
 * translates only those, never on open, ahead or in the background, so nothing spends without a tap. A tap is this
 * reader's own this session, or one that queued the chapter while the queue still holds it ([queued],
 * [TranslationQueue.asked]); the reader reads the queue's asks, never the reverse, so its own tap never becomes
 * permission for the queue to pay.
 */
class AskedChapters(private val type: StoredType, private val queued: StateFlow<Set<ChapterKey>>) {
    private val asked = ConcurrentHashMap.newKeySet<Long>()

    fun ask(chapterId: Long) {
        asked += chapterId
    }

    /** Whether [chapterId] may be sent to the engine: always to a free one, to a [paid] one only once asked. */
    fun mayTranslate(chapterId: Long, paid: Boolean) =
        !paid || chapterId in asked || ChapterKey(type, chapterId) in queued.value

    /** Each chapter a tap queued since this was collected, for a reader showing it unasked to plan it again. */
    val queuedAsks: Flow<Long> = flow {
        var before = own(queued.value)
        queued.collect { all ->
            val now = own(all)
            (now - before).forEach { emit(it) }
            before = now
        }
    }

    private fun own(keys: Set<ChapterKey>) = keys.filter { it.type == type }.mapTo(HashSet()) { it.chapterId }
}
