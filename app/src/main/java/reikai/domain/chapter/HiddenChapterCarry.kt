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

    /** Only the source migration's matched releases can donate a hidden mark. */
    internal suspend fun await(
        type: StoredType,
        fromSource: String,
        toSource: String,
        replacements: Map<String, String>,
    ) {
        val hidden = hidden(type)
        if (hidden.get().isEmpty()) return
        val keys = replacements.entries.associate { (old, url) ->
            hiddenChapterKey(fromSource, old) to hiddenChapterKey(toSource, url)
        }
        hidden.changeHidden { it.hidingAs(keys) }
    }

    /** Recovery protects the individual source mark even when its merged row is visible. */
    internal fun sourceMarks(type: StoredType): (String, String) -> Boolean {
        val marks = hidden(type).get()
        return { source, url -> marks.hasSourceMark(hiddenChapterKey(source, url)) }
    }

    internal fun hiddenType(key: String) = StoredType.entries.firstOrNull { hidden(it).key() == key }

    /** A settings backup has no release keys. Keep local marks and their timestamps at disputed addresses. */
    internal fun restoredMarks(type: StoredType, incoming: Set<String>, reserved: Set<String>): Set<String> {
        if (reserved.isEmpty()) return incoming
        val current = hidden(type).get()
        return incoming.unhiding(reserved) + (current - current.unhiding(reserved))
    }

    internal suspend fun restoreUnavailable(type: StoredType, incoming: Set<String>, owners: Set<String>) {
        hidden(type).changeHidden { current ->
            val missing = owners - current
            current + (incoming - incoming.unhiding(missing))
        }
    }

    private fun hidden(type: StoredType) = when (type) {
        StoredType.MANGA -> mangaPreferences.hiddenChapters()
        StoredType.NOVELS -> novelPreferences.hiddenChapters()
    }
}
