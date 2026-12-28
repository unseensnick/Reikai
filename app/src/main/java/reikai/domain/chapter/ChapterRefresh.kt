package reikai.domain.chapter

import reikai.domain.library.StoredType
import tachiyomi.domain.chapter.service.ChapterRecognition

/** Keep the previous listing until a refresh can account for the stored chapters. */
class ChapterRefreshDeferred : Exception()

/** Remote omissions are handled by recovery. Only verified local absences can reach the delete list. */
internal suspend fun <T> LocalChapterTombstones.confirmLocalRemovals(
    type: StoredType,
    local: Boolean,
    series: String,
    unlisted: List<T>,
    listed: Collection<String>,
    identity: (T) -> SyncedChapter,
): List<T> {
    if (!local) return emptyList()
    val missing = unlisted.map(identity)
    val held = held(type, local, series, missing)
    val removed = unlisted.filterIndexed { index, _ -> missing[index].url !in held }
    confirm(type, local, missing.filterNot { it.url in held }, listed)
    return removed
}

private data class WrittenLabel(val volume: Double?, val number: String?, val extra: Boolean) {
    constructor(name: String) : this(volumeNumberIn(name), ChapterRecognition.writtenNumber(name), isExtraChapter(name))

    // Replacing a known label with a bare one could let a later refresh reuse the address.
    fun canBecome(next: WrittenLabel, corrected: Boolean): Boolean =
        (volume == null || next.volume != null) &&
            (number == null || next.number != null) &&
            !conflictsWith(next, corrected)

    fun conflictsWith(other: WrittenLabel, corrected: Boolean = false): Boolean {
        if (extra != other.extra) return true
        if (volume != null && other.volume != null && volume != other.volume) return true
        if (number == null || other.number == null || number == other.number) return false
        return !corrected || number.last().isLetter() || other.number.last().isLetter()
    }
}

internal fun labelsConflict(first: String, second: String): Boolean =
    first != second && WrittenLabel(first).conflictsWith(WrittenLabel(second))

private fun labelChanged(previous: String, next: String, corrected: Boolean): Boolean =
    previous != next && !WrittenLabel(previous).canBecome(WrittenLabel(next), corrected)

/** Preserve the first listing as before, unless two different releases occupy the same address. */
internal fun <T : Any> List<T>.distinctChapters(
    url: (T) -> String,
    number: (T) -> Double?,
    name: (T) -> String,
): List<T> {
    val listing = ChapterListing(number, name)
    forEach { listing.add(url(it), it) }
    return listing.chapters()
}

internal class ChapterListing<T : Any>(
    private val number: (T) -> Double?,
    private val name: (T) -> String,
) {
    private val distinct = linkedMapOf<String, T>()

    fun add(key: String, chapter: T) {
        val previous = distinct.putIfAbsent(key, chapter) ?: return
        // Keeping the bare label could mask a later row's conflict with the stored release.
        val incoming = number(chapter)
        if ((incoming != null && incoming >= 0.0 && incoming != number(previous)) ||
            labelChanged(name(chapter), name(previous), corrected = false)
        ) {
            throw ChapterRefreshDeferred()
        }
    }

    fun chapters(): List<T> = distinct.values.toList()
}

/** Remote retention never passes its rows to the repositories' delete lists. */
internal class RemoteRefresh(
    private val recovery: ChapterRecovery?,
    private val listing: RemoteListing,
    private val plan: RemoteRefreshPlan,
    preserve: Set<String>,
) {
    private val skipped = preserve + plan.blocked + plan.moves.map { it.to }

    val changed: Boolean get() = plan.retain.isNotEmpty() || plan.moves.isNotEmpty()

    fun skip(url: String): Boolean = url in skipped

    fun keepUnread(url: String): Boolean = url in plan.keepUnread

    suspend fun <T> commit(write: suspend () -> T): T =
        if (recovery == null) write() else recovery.commit(listing, plan, write)
}

/** Local file absence is checked independently and the local write keeps a tombstone. */
internal suspend fun <T> OverriddenChapters<T>.prepareRefresh(
    local: Boolean,
    recovery: (() -> ChapterRecovery)?,
    type: StoredType,
    owner: Long,
    source: String,
    titleUrl: String,
    complete: Boolean,
    missing: List<T>,
    stored: Map<String, T>,
    corrections: Map<String, *>,
    id: (T) -> Long,
    url: (T) -> String,
    name: (T) -> String,
    number: (T) -> Double,
    groups: (T) -> List<String>,
    order: (T) -> Long,
    credit: (T) -> String?,
    rawNumber: ((T) -> Double?)? = null,
    numbersConflict: (T, T) -> Boolean,
): RemoteRefresh? {
    if (local) return null
    val disputed = mutableSetOf<String>()
    val preserve = mutableSetOf<String>()
    val arrivals = mutableListOf<ReleaseCandidate>()
    val absent = missing.mapTo(mutableListOf()) { SyncedChapter(id(it), url(it)) }
    val renumbered: Set<String> = if (moved.isEmpty()) emptySet() else moved.mapTo(hashSetOf()) { it.url }
    var manager: ChapterRecovery? = null
    var pending = emptySet<Long>()
    for (chapter in chapters) {
        val key = url(chapter)
        val previous = stored[key]
        if (previous == null) {
            arrivals += ReleaseCandidate(key, name(chapter), number(chapter), groups(chapter), order(chapter))
            continue
        }
        // A transfer retry verifies the release and file names recorded at the move. Read the
        // queue once, only if an existing release could change those facts. Order alone is safe.
        val credits = groups(chapter)
        val creditChanged = (credits.isNotEmpty() || credit(chapter) != null) &&
            (groups(previous) != credits || credit(previous) != credit(chapter))
        val releaseChanged = creditChanged || name(previous) != name(chapter) ||
            number(previous) != number(chapter) || key in renumbered ||
            (rawNumber != null && rawNumber(previous) != rawNumber(chapter))
        if (releaseChanged && recovery != null) {
            if (manager == null) {
                manager = recovery()
                pending = manager.pending(type, owner)
            }
            if (id(previous) in pending) {
                preserve += key
                continue
            }
        }
        val corrected = key in corrections
        val changed = labelChanged(name(previous), name(chapter), corrected)
        val conflict = !corrected && numbersConflict(previous, chapter)
        if (!changed && !conflict) continue
        if (recovery == null) throw ChapterRefreshDeferred()
        // Missing labels on a shorter response cannot erase the last known volume or number.
        if (!conflict && !WrittenLabel(name(previous)).conflictsWith(WrittenLabel(name(chapter)), corrected)) {
            preserve += key
            continue
        }
        if (!complete) throw ChapterRefreshDeferred()
        disputed += key
        absent += SyncedChapter(id(previous), key)
    }
    if (absent.isEmpty() && arrivals.isEmpty() && preserve.isEmpty()) return null
    val writer = if (absent.isEmpty() && arrivals.isEmpty()) null else manager ?: recovery?.invoke()
    if (writer == null && absent.isNotEmpty()) throw ChapterRefreshDeferred()
    val listing = RemoteListing(type, owner, source, titleUrl, complete, absent, arrivals, disputed)
    val plan = writer?.prepare(listing) ?: RemoteRefreshPlan(emptyList(), emptyList(), emptySet())
    return RemoteRefresh(writer, listing, plan, preserve)
}

internal suspend fun <T> RemoteRefresh?.commitRefresh(write: suspend () -> T): T =
    if (this == null) write() else commit(write)
