package reikai.domain.chapter

import dev.zacsweers.metro.Inject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import reikai.data.chapter.ReleaseRow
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

    // A source can reuse a link. While another edition occupies it, keep the original hide and
    // its timestamp on the release. No such key can collide with a source|URL preference.
    private fun ReleaseRow.parkedKey() = key?.let { PARKED + it.replace("%", "%25").replace("|", "%7C") }

    internal fun parked(type: StoredType, row: ReleaseRow) = hidden(type).get().hasSourceMark(row.parkedKey())

    /** Called while owner writes are still serialized, only after the release transaction committed. */
    internal suspend fun reconcile(type: StoredType, before: List<ReleaseRow>, after: suspend () -> List<ReleaseRow>) {
        val preference = hidden(type)
        val marks = preference.get()
        if (marks.isEmpty() || before.none {
                marks.hasSourceMark(hiddenChapterKey(it.source, it.url)) || marks.hasSourceMark(it.parkedKey())
            }
        ) {
            return
        }
        withContext(NonCancellable) {
            val current = after().associateBy { it.id }
            val live = current.values.filter { it.since == null }.associateBy { it.url }
            val owners = before.groupingBy { it.url }.eachCount()
            val moves = buildMap {
                for (prior in before) {
                    val row = current[prior.id] ?: continue
                    val parked = row.parkedKey() ?: continue
                    if (prior.since == null && row.since == null && prior.url != row.url && prior.url !in live) {
                        put(hiddenChapterKey(prior.source, prior.url), hiddenChapterKey(row.source, row.url))
                    } else if (row.since == null && prior.since != null) {
                        put(parked, hiddenChapterKey(row.source, row.url))
                        // Alone at its link it was never parked, so its mark is still under that link.
                        if (prior.url != row.url && prior.url !in live && owners.getValue(prior.url) == 1) {
                            put(hiddenChapterKey(prior.source, prior.url), hiddenChapterKey(row.source, row.url))
                        }
                    } else if (row.since != null && (row.url in live || row.confirmed == null) &&
                        (prior.since == null || owners.getValue(prior.url) == 1)
                    ) {
                        put(hiddenChapterKey(prior.source, prior.url), parked)
                    }
                }
            }
            if (moves.isNotEmpty()) {
                preference.changeHidden { set -> set.movingHidden(moves.filterKeys { it in set }) }
            }
        }
    }

    /** Recovery protects the individual source mark even when its merged row is visible. */
    internal fun sourceMarks(type: StoredType): (String, String) -> Boolean {
        val marks = hidden(type).get()
        return { source, url -> marks.hasSourceMark(hiddenChapterKey(source, url)) }
    }

    internal fun hiddenType(key: String) = StoredType.entries.firstOrNull { hidden(it).key() == key }

    /** Keep local marks and their times at disputed addresses and on parked releases, which only this device knows. */
    internal fun restoredMarks(type: StoredType, incoming: Set<String>, reserved: Set<String>): Set<String> {
        val current = hidden(type).get()
        val parked = current.filterTo(hashSetOf()) { it.startsWith(PARKED) }
        if (reserved.isEmpty() && parked.isEmpty()) return incoming
        val kept = reserved + parked
        return incoming.unhiding(kept) + (current - current.unhiding(kept))
    }

    internal suspend fun restoreUnavailable(type: StoredType, incoming: Set<String>, owners: Set<String>) {
        hidden(type).changeHidden { current ->
            val missing = owners - current
            current + (incoming - incoming.unhiding(missing))
        }
    }

    /** Hides at its links here each chapter [incoming] hid at another, and frees the old link unless it is [kept]. */
    internal suspend fun restoreMoved(
        type: StoredType,
        incoming: Set<String>,
        moves: Map<String, Set<String>>,
        kept: Set<String>,
    ) {
        hidden(type).changeHidden { current ->
            current.unhiding(moves.keys - kept + moves.values.flatten()) + incoming.hiddenAt(moves)
        }
    }

    private companion object {
        const val PARKED = "release:"
    }

    private fun hidden(type: StoredType) = when (type) {
        StoredType.MANGA -> mangaPreferences.hiddenChapters()
        StoredType.NOVELS -> novelPreferences.hiddenChapters()
    }
}
