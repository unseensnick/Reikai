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

/**
 * Keep one row per link, the one saying most about its chapter. Two different releases at one link leave a
 * [stored] row alone; a link not stored yet takes the first, so the chapter is never left out of the list.
 */
internal fun <T : Any> List<T>.distinctChapters(
    url: (T) -> String,
    number: (T) -> Double?,
    conflicts: MutableSet<String>? = null,
    stored: (String) -> Boolean = { true },
    name: (T) -> String,
): List<T> {
    val listing = ChapterListing(number, name, conflicts, stored)
    forEach { listing.add(url(it), it) }
    return listing.chapters()
}

internal class ChapterListing<T : Any>(
    private val number: (T) -> Double?,
    private val name: (T) -> String,
    private val conflicts: MutableSet<String>? = null,
    private val stored: (String) -> Boolean = { true },
) {
    private val distinct = linkedMapOf<String, T>()

    fun add(key: String, chapter: T) {
        if (conflicts?.contains(key) == true) return
        val previous = distinct.putIfAbsent(key, chapter) ?: return
        if (name(previous).isNotBlank() && name(previous) == name(chapter)) return
        val incoming = number(chapter)?.takeIf(::isRecognizedChapterNumber)
        val known = number(previous)?.takeIf(::isRecognizedChapterNumber)
        val gained = labelChange(name(chapter), name(previous))
        val lost = labelChange(name(previous), name(chapter))
        when {
            (incoming != null && known != null && incoming != known) || gained.differs || lost.differs -> {
                if (!stored(key)) return
                if (conflicts == null) throw ChapterRefreshDeferred()
                conflicts += key
                distinct.remove(key)
            }
            // Keeping the bare label could mask a later row's conflict with the stored release.
            gained == LabelChange.INCOMPLETE || (known == null && incoming != null && lost == LabelChange.NONE) ->
                distinct[key] = chapter
        }
    }

    private val LabelChange.differs get() = this == LabelChange.NUMBER || this == LabelChange.EDITION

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
    private val destinations = plan.moves.mapTo(hashSetOf()) { it.to }
    private val skipped = preserve + plan.blocked + destinations

    val changed: Boolean get() = plan.retain.isNotEmpty() || plan.moves.isNotEmpty()

    fun skip(url: String): Boolean = url in skipped && url !in plan.replacements

    private val sources by lazy(LazyThreadSafetyMode.NONE) { listing.arrivals.associate { it.url to it.number } }

    /** Whether the stored chapter at [url] is not, or not yet, the one listed there, so nothing of the listing is its. */
    fun holds(url: String) = skip(url) || replace(url) || keepLabel(url)

    fun sourceNumber(url: String) = listing.conflicts[url]?.number
        ?: if (replace(url) || skip(url)) sources[url] else null

    fun replace(url: String) = url in plan.replacements

    fun keepLabel(url: String) = url in incomplete

    /** Whether a stored chapter moved to [url]. */
    fun moved(url: String) = url in destinations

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
    recoveryPreferences: (() -> RecoveryPreferences)?,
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
        key to ReleaseCandidate(
            key,
            name(row),
            sourceNumber,
            groups(row),
            order(row),
            page?.invoke(row),
            match(row),
            rawNumber?.invoke(row),
        )
    }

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
            // One not known before is learned, not changed
            rawNumber?.invoke(previous)?.let { it != rawNumber(chapter) } == true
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
        if (!releaseChanged && match(previous) == match(chapter)) continue
        val previousName = name(previous)
        val change = labelChange(previousName, next.name)
        if (!complete) {
            if (change == LabelChange.NUMBER || change == LabelChange.EDITION) {
                if (deferIncomplete) throw ChapterRefreshDeferred(needsFullListing = true)
                preserve += key
            }
            if (change == LabelChange.INCOMPLETE) preserve += key
            continue
        }
        when (change) {
            LabelChange.NUMBER, LabelChange.EDITION -> changes[key] = next
            LabelChange.INCOMPLETE -> if (next.name.isBlank() || WrittenLabel(previousName).volume != null) {
                incomplete += key
            }
            LabelChange.NONE -> if (previousName != next.name && previousName.isNotBlank() &&
                WrittenLabel(previousName).number == null
            ) {
                val written = WrittenLabel(next.name).number ?: continue
                if (written.toDoubleOrNull()?.let { sameSourceNumber(originalNumber(previous), it) } != true) {
                    changes[key] = next
                }
            }
        }
    }
    if (changes.isNotEmpty()) {
        for (key in manager?.returning(type, owner, changes).orEmpty()) {
            absent += SyncedChapter(id(stored.getValue(key)), key)
            conflicts[key] = checkNotNull(changes.remove(key))
        }
    }
    // Unchanged listings normally skip the recovery service entirely.
    val resume = complete && absent.isEmpty() && changes.isEmpty() && preserve.isEmpty() && incomplete.isEmpty() &&
        recoveryPreferences?.invoke()?.let { !it.reviewMoves() && it.held(type, owner).isNotEmpty() } == true
    val needsLedger = absent.isNotEmpty() || arrivals.isNotEmpty() || changes.isNotEmpty() || resume
    if (!needsLedger && preserve.isEmpty() && incomplete.isEmpty()) return null
    val writer = if (needsLedger) manager ?: recovery?.invoke() else null
    if (writer == null && (absent.isNotEmpty() || changes.isNotEmpty())) throw ChapterRefreshDeferred()
    val surviving = candidates.filterKeys { it in stored && it !in conflicts }
    val listing = RemoteListing(
        type, owner, source, titleUrl, complete, absent, arrivals, conflicts.keys, conflicts, changes, surviving,
    )
    val plan = writer?.prepare(listing) ?: RemoteRefreshPlan(emptyList(), emptyList(), emptySet())
    return RemoteRefresh(writer, listing, plan, preserve, incomplete)
}

internal suspend fun <T> RemoteRefresh?.commitRefresh(write: suspend (Set<String>) -> T): T =
    if (this == null) write(emptySet()) else commit(write)
