package reikai.domain.chapter

import dev.zacsweers.metro.Inject
import reikai.domain.library.StoredType
import reikai.domain.manga.MangaPreferences
import reikai.domain.novel.NovelPreferences

/**
 * Hides a chapter that takes another's place with that one's fetch date, dated as it was: with the date alone,
 * [hiddenRows] would read the new copy as one the user had already seen beside the hidden one.
 */
@Inject
class HiddenChapterCarry(
    private val mangaPreferences: MangaPreferences,
    private val novelPreferences: NovelPreferences,
) {

    /** Only the old file address confirmed by local recovery can donate a hidden mark. */
    suspend fun revived(type: StoredType, source: String, origins: Map<String, String>) {
        if (origins.none { (url, old) -> url != old }) return
        val hidden = hidden(type)
        if (hidden.get().isEmpty()) return
        hidden.changeHidden { set ->
            val moved = buildMap {
                origins.forEach { (url, old) ->
                    val from = hiddenChapterKey(source, old)
                    val to = hiddenChapterKey(source, url)
                    if (from != to && from in set) put(from, to)
                }
            }
            if (moved.isEmpty()) set else set.movingHidden(moved)
        }
    }

    /**
     * Hides each chapter of [to] whose number in [from] the user had hidden, every chapter of that number, since one
     * left in view says they still wanted it. The numbers are by url, matched as the fetch dates are.
     */
    suspend fun await(
        type: StoredType,
        fromSource: String,
        from: Map<String, Double>,
        toSource: String,
        to: Map<String, Double>,
    ) {
        val hidden = hidden(type)
        val fromByNumber = from.recognised().groupBy({ chapterNumberKey(it.value) }) {
            hiddenChapterKey(fromSource, it.key)
        }
        val replaced = to.recognised().mapNotNull { (url, number) ->
            fromByNumber[chapterNumberKey(number)]?.let { hiddenChapterKey(toSource, url) to it }
        }
        if (replaced.isEmpty() || hidden.get().isEmpty()) return
        hidden.changeHidden { set -> replaced.fold(set) { carried, (key, from) -> carried.hidingAs(key, from) } }
    }

    /** Recovery protects the individual source mark even when its merged row is visible. */
    internal fun sourceMarks(type: StoredType): (String, String) -> Boolean {
        val marks = hidden(type).get()
        return { source, url -> marks.hasSourceMark(hiddenChapterKey(source, url)) }
    }

    private fun hidden(type: StoredType) = when (type) {
        StoredType.MANGA -> mangaPreferences.hiddenChapters()
        StoredType.NOVELS -> novelPreferences.hiddenChapters()
    }

    private fun Map<String, Double>.recognised() = entries.filter { isRecognizedChapterNumber(it.value) }
}
