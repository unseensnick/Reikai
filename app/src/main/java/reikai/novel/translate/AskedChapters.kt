package reikai.novel.translate

import java.util.concurrent.ConcurrentHashMap

/**
 * The chapters a reader was asked to translate this session, for manga and novels alike: an engine that charges per
 * use translates those alone, never on open, ahead or in the background, so nothing spends without a tap.
 */
class AskedChapters {
    private val asked = ConcurrentHashMap.newKeySet<Long>()

    fun ask(chapterId: Long) {
        asked += chapterId
    }

    /** Whether [chapterId] may be sent to the engine: always to a free one, to a [paid] one only once asked. */
    fun mayTranslate(chapterId: Long, paid: Boolean) = !paid || chapterId in asked
}
