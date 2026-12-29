package reikai.domain.chapter

import reikai.domain.library.StoredType

/** Keep the previous listing until a refresh can account for the stored chapters. */
class ChapterRefreshDeferred(val needsFullListing: Boolean = false) : Exception()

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

/** Preserve the first listing as before, unless two different releases occupy the same address. */
internal fun <T : Any> List<T>.distinctChapters(
    url: (T) -> String,
    number: (T) -> Double?,
    conflicts: MutableSet<String>? = null,
    name: (T) -> String,
): List<T> {
    val listing = ChapterListing(number, name, conflicts)
    forEach { listing.add(url(it), it) }
    return listing.chapters()
}

internal class ChapterListing<T : Any>(
    private val number: (T) -> Double?,
    private val name: (T) -> String,
    private val conflicts: MutableSet<String>? = null,
) {
    private val distinct = linkedMapOf<String, T>()

    fun add(key: String, chapter: T) {
        if (conflicts?.contains(key) == true) return
        val previous = distinct.putIfAbsent(key, chapter) ?: return
        if (name(previous).isNotBlank() && name(previous) == name(chapter)) return
        // Keeping the bare label could mask a later row's conflict with the stored release.
        val incoming = number(chapter)
        val stored = number(previous)
        if ((incoming != stored && (incoming?.let { it >= 0 } == true || stored?.let { it >= 0 } == true)) ||
            labelChange(name(chapter), name(previous), corrected = false) != LabelChange.NONE ||
            labelChange(name(previous), name(chapter), corrected = false) != LabelChange.NONE
        ) {
            if (conflicts == null) throw ChapterRefreshDeferred()
            conflicts += key
            distinct.remove(key)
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
    private val incomplete: Set<String>,
) {
    private val skipped = preserve + plan.blocked + plan.moves.map { it.to }

    val changed: Boolean get() = plan.retain.isNotEmpty() || plan.moves.isNotEmpty()

    fun skip(url: String): Boolean = url in skipped && url !in plan.replacements

    fun replace(url: String) = url in plan.replacements

    fun keepLabel(url: String) = url in incomplete

    fun keepUnread(url: String): Boolean = url in plan.keepUnread || url in plan.fresh

    fun quiet(url: String): Boolean = url in plan.keepUnread && url !in plan.fresh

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
    page: ((T) -> String)? = null,
    numbersConflict: (T, T) -> Boolean,
): RemoteRefresh? {
    if (local) return null
    val disputed = mutableSetOf<String>()
    val preserve = mutableSetOf<String>()
    val incomplete = mutableSetOf<String>()
    val conflicts = mutableMapOf<String, ReleaseCandidate>()
    val arrivals = mutableListOf<ReleaseCandidate>()
    val absent = missing.mapTo(mutableListOf()) { SyncedChapter(id(it), url(it)) }
    val renumbered: Set<String> = if (moved.isEmpty()) emptySet() else moved.mapTo(hashSetOf()) { it.url }
    val shifted by lazy(LazyThreadSafetyMode.NONE) {
        fun position(row: T) = ChapterPosition(url(row), name(row), number(row), groups(row), credit(row))
        complete && missing.isEmpty() && stored.size >= 2 && chapters.size >= stored.size &&
            chapters.none { url(it) in corrections } &&
            positionsShifted(stored.values.map(::position), chapters.map(::position))
    }
    var manager: ChapterRecovery? = null
    var pending = emptySet<Long>()
    for (chapter in chapters) {
        val key = url(chapter)
        val previous = stored[key]
        if (previous == null) {
            arrivals += ReleaseCandidate(
                key,
                name(chapter),
                number(chapter),
                groups(chapter),
                order(chapter),
                page?.invoke(chapter),
            )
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
        val conflict = !corrected && numbersConflict(previous, chapter)
        if (sameChapterAtAddress(
                name(previous),
                name(chapter),
                rawNumber?.invoke(previous) ?: number(previous),
                rawNumber?.invoke(chapter) ?: number(chapter),
                corrected,
                creditChanged,
                conflict,
            )
        ) {
            continue
        }
        if (shifted) continue
        // A shorter response cannot erase the last known volume or number.
        if (!conflict && labelChange(name(previous), name(chapter), corrected) == LabelChange.INCOMPLETE) {
            incomplete += key
            continue
        }
        if (!complete) throw ChapterRefreshDeferred(needsFullListing = true)
        if (recovery == null) throw ChapterRefreshDeferred()
        disputed += key
        conflicts[key] =
            ReleaseCandidate(key, name(chapter), number(chapter), credits, order(chapter), page?.invoke(chapter))
        absent += SyncedChapter(id(previous), key)
    }
    if (absent.isEmpty() && arrivals.isEmpty() && preserve.isEmpty() && incomplete.isEmpty()) return null
    val writer = if (absent.isEmpty() && arrivals.isEmpty()) null else manager ?: recovery?.invoke()
    if (writer == null && absent.isNotEmpty()) throw ChapterRefreshDeferred()
    val listing = RemoteListing(type, owner, source, titleUrl, complete, absent, arrivals, disputed, conflicts)
    val plan = writer?.prepare(listing) ?: RemoteRefreshPlan(emptyList(), emptyList(), emptySet())
    return RemoteRefresh(writer, listing, plan, preserve, incomplete)
}

internal suspend fun <T> RemoteRefresh?.commitRefresh(write: suspend () -> T): T =
    if (this == null) write() else commit(write)
