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
            labelChange(name(chapter), name(previous)) != LabelChange.NONE ||
            labelChange(name(previous), name(chapter)) != LabelChange.NONE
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

    private val sources by lazy(LazyThreadSafetyMode.NONE) { listing.arrivals.associate { it.url to it.number } }

    fun sourceNumber(url: String) = listing.conflicts[url]?.number
        ?: if (replace(url) || skip(url)) sources[url] else null

    fun replace(url: String) = url in plan.replacements

    fun keepLabel(url: String) = url in incomplete

    fun keepUnread(url: String): Boolean = url in plan.keepUnread || url in plan.fresh

    fun carryRead(url: String) = url in plan.readOnly

    fun quiet(url: String): Boolean = url in plan.keepUnread && url !in plan.fresh

    suspend fun <T> commit(write: suspend (Set<String>) -> T): T =
        if (recovery == null) write(emptySet()) else recovery.commit(listing, plan, write)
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
    corrections: Map<String, ChapterNumberOverride>,
    id: (T) -> Long,
    url: (T) -> String,
    name: (T) -> String,
    number: (T) -> Double,
    groups: (T) -> List<String>,
    order: (T) -> Long,
    credit: (T) -> String?,
    match: (T) -> ChapterMatch,
    rawNumber: ((T) -> Double?)? = null,
    page: ((T) -> String)? = null,
    deferIncomplete: Boolean = true,
    recoveryPreferences: RecoveryPreferences?,
): RemoteRefresh? {
    if (local) return null
    val preserve = mutableSetOf<String>()
    val incomplete = mutableSetOf<String>()
    val conflicts = mutableMapOf<String, ReleaseCandidate>()
    val changes = mutableMapOf<String, ReleaseCandidate>()
    val arrivals = mutableListOf<ReleaseCandidate>()
    val absent = missing.mapTo(mutableListOf()) { SyncedChapter(id(it), url(it)) }
    val updates = moved.associate { it.url to it.sourceNumber }
    fun originalNumber(row: T) = corrections[url(row)]?.sourceNumber ?: number(row)
    val candidates = chapters.associate { row ->
        val key = url(row)
        val sourceNumber = updates[key] ?: originalNumber(row)
        key to ReleaseCandidate(key, name(row), sourceNumber, groups(row), order(row), page?.invoke(row), match(row))
    }
    var reordered = false
    val pairing by lazy(LazyThreadSafetyMode.NONE) {
        val old = stored.values.map { ChapterPosition(url(it), name(it), originalNumber(it), groups(it), match(it)) }
        val listed = candidates.values.map { it.position() }
        matchChapters(old, listed, complete, titleUrl = titleUrl, reordered = reordered)
    }
    val matched by lazy(LazyThreadSafetyMode.NONE) { pairing.pairs.entries.associate { it.key.url to it.value.url } }
    val destinations by lazy(LazyThreadSafetyMode.NONE) { matched.values.toHashSet() }
    var manager: ChapterRecovery? = null
    var pending = emptySet<Long>()
    for (chapter in chapters) {
        val key = url(chapter)
        val next = candidates.getValue(key)
        val previous = stored[key]
        if (previous == null) {
            arrivals += next
            continue
        }
        // A transfer retry verifies the release and file names recorded at the move. Read the
        // queue once, only if an existing release could change those facts. Order alone is safe.
        val credits = groups(chapter)
        val creditChanged = (credits.isNotEmpty() || credit(chapter) != null) &&
            (groups(previous) != credits || credit(previous) != credit(chapter))
        val releaseChanged = creditChanged || name(previous) != name(chapter) ||
            number(previous) != number(chapter) || key in updates ||
            (rawNumber != null && rawNumber(previous) != rawNumber(chapter))
        if (releaseChanged && recovery != null) {
            if (manager == null) {
                manager = recovery()
                pending = manager.pending(type, owner)
                reordered = complete && manager.reordered(type, owner)
            }
            if (id(previous) in pending) {
                preserve += key
                continue
            }
        }
        if (!releaseChanged && match(previous) == match(chapter)) continue
        if (!complete) {
            if (matched[key] != key && deferIncomplete) throw ChapterRefreshDeferred(needsFullListing = true)
            if (matched[key] != key || key in pairing.incomplete) preserve += key
            continue
        }
        if (matched[key] != key) {
            absent += SyncedChapter(id(previous), key)
            if (key in matched || key in destinations) arrivals += next else conflicts[key] = next
        } else if (key in pairing.corrections) {
            changes[key] = next
        } else if (key in pairing.incomplete) {
            incomplete += key
        }
    }
    // An explicit reversal can resolve a single disagreement. A returning edition
    // must instead be checked against its retained row.
    val conflict = conflicts.values.singleOrNull()
    if (conflict != null && absent.size == 1 &&
        manager?.reversesLabel(type, owner, absent.single().id, conflict.name) == true
    ) {
        absent.clear()
        conflicts.clear()
        changes[conflict.url] = conflict
    }
    if (changes.isNotEmpty()) {
        for (key in manager?.returning(type, owner, changes).orEmpty()) {
            absent += SyncedChapter(id(stored.getValue(key)), key)
            conflicts[key] = checkNotNull(changes.remove(key))
        }
    }
    // Unchanged listings normally skip the recovery service entirely.
    val resume = complete && absent.isEmpty() && changes.isEmpty() && preserve.isEmpty() && incomplete.isEmpty() &&
        recoveryPreferences != null && !recoveryPreferences.reviewMoves() &&
        recoveryPreferences.heldMoves(type, owner).isSet()
    val needsLedger = absent.isNotEmpty() || arrivals.isNotEmpty() || changes.isNotEmpty() || resume
    if (!needsLedger && preserve.isEmpty() && incomplete.isEmpty()) return null
    val writer = if (needsLedger) manager ?: recovery?.invoke() else null
    if (writer == null && (absent.isNotEmpty() || changes.isNotEmpty())) throw ChapterRefreshDeferred()
    val surviving = candidates.filterKeys { it in stored && it !in conflicts }
    val listing = RemoteListing(
        type, owner, source, titleUrl, complete, absent, arrivals, conflicts.keys, conflicts, changes, surviving,
        if (complete && absent.isNotEmpty() && arrivals.isNotEmpty()) pairing else null,
    )
    val plan = writer?.prepare(listing) ?: RemoteRefreshPlan(emptyList(), emptyList(), emptySet())
    return RemoteRefresh(writer, listing, plan, preserve, incomplete)
}

internal suspend fun <T> RemoteRefresh?.commitRefresh(write: suspend (Set<String>) -> T): T =
    if (this == null) write(emptySet()) else commit(write)
