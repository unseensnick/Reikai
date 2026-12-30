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
    rawNumber: ((T) -> Double?)? = null,
    page: ((T) -> String)? = null,
    deferIncomplete: Boolean = true,
    recoveryPreferences: RecoveryPreferences?,
): RemoteRefresh? {
    if (local) return null
    val disputed = mutableSetOf<String>()
    val preserve = mutableSetOf<String>()
    val incomplete = mutableSetOf<String>()
    val conflicts = mutableMapOf<String, ReleaseCandidate>()
    val changes = mutableMapOf<String, ReleaseCandidate>()
    val arrivals = mutableListOf<ReleaseCandidate>()
    val absent = missing.mapTo(mutableListOf()) { SyncedChapter(id(it), url(it)) }
    val updates = moved.associate { it.url to it.sourceNumber }
    val shifted by lazy(LazyThreadSafetyMode.NONE) {
        fun position(row: T) = ChapterPosition(url(row), name(row), number(row))
        complete && stored.size >= 2 &&
            chapters.none { url(it) in corrections } &&
            positionsShifted(stored.values.map(::position), chapters.map(::position))
    }
    val visibleNames by lazy(LazyThreadSafetyMode.NONE) { chapters.groupingBy(name).eachCount() }
    val priorNames by lazy(LazyThreadSafetyMode.NONE) { stored.values.groupingBy(name).eachCount() }
    fun movedElsewhere(old: String, current: String) = complete && old != current && old.isNotBlank() &&
        visibleNames[old] == 1 && priorNames[old] == 1

    // A rolling URL can also receive a numbering correction. A repeated caption or
    // a part marker alone cannot identify its previous occupant.
    fun title(label: String) = releaseTitle(label.trim().lowercase())
    val priorTitles by lazy(LazyThreadSafetyMode.NONE) { stored.values.groupingBy { title(name(it)) }.eachCount() }
    val visibleTitles by lazy(LazyThreadSafetyMode.NONE) { chapters.groupingBy { title(name(it)) }.eachCount() }
    fun sameTitle(old: String, next: String): Boolean {
        val caption = title(old)
        if (caption.isBlank() || caption != title(next)) return false
        val a = WrittenLabel(old)
        val b = WrittenLabel(next)
        // Only the numbered label can distinguish a prose subtitle from a bare part.
        return a.volume == b.volume && a.shape == b.shape && b.installment() == null &&
            priorTitles[caption] == 1 && visibleTitles[caption] == 1
    }

    fun previousNumber(row: T) = corrections[url(row)]?.sourceNumber ?: number(row)
    val largest by lazy(LazyThreadSafetyMode.NONE) { stored.values.maxOf(::previousNumber) }
    var manager: ChapterRecovery? = null
    var pending = emptySet<Long>()
    for (chapter in chapters) {
        val key = url(chapter)
        val previous = stored[key]
        if (previous == null) {
            arrivals += ReleaseCandidate(
                key,
                name(chapter),
                updates[key] ?: corrections[key]?.sourceNumber ?: number(chapter),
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
            number(previous) != number(chapter) || key in updates ||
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
        val change = labelChange(name(previous), name(chapter))
        val relocated = movedElsewhere(name(previous), name(chapter))
        if (change == LabelChange.NONE && !relocated) {
            if (name(previous) == name(chapter) || !isRecognizedChapterNumber(previousNumber(previous))) continue
            val next = WrittenLabel(name(chapter)).number?.toDoubleOrNull() ?: continue
            if (next <= largest) continue
        }
        if (shifted) continue
        if (change == LabelChange.INCOMPLETE && !relocated) {
            if (name(chapter).isBlank() || WrittenLabel(name(previous)).volume != null) incomplete += key
            continue
        }
        if (!complete) {
            if (deferIncomplete) throw ChapterRefreshDeferred(needsFullListing = true)
            preserve += key
            continue
        }
        changes[key] =
            ReleaseCandidate(key, name(chapter), number(chapter), credits, order(chapter), page?.invoke(chapter))
    }
    if (changes.isNotEmpty()) {
        // A whole run changing together is stronger evidence than one corrected chapter.
        val reset = changes.size > 1 && changes.size > stored.size / 2
        val returning = manager?.returning(type, owner, changes).orEmpty()
        for ((key, next) in changes.toMap()) {
            val old = stored.getValue(key)
            val elsewhere = movedElsewhere(name(old), next.name)
            val written = WrittenLabel(next.name).number?.toDoubleOrNull()
            val latest = !reset && written != null && written > largest && !sameTitle(name(old), next.name) &&
                manager?.reversesLabel(type, owner, id(old), next.name) != true
            if (!reset && !elsewhere && !latest && key !in returning) continue
            changes.remove(key)
            disputed += key
            conflicts[key] = next.copy(number = updates[key] ?: corrections[key]?.sourceNumber ?: next.number)
            absent += SyncedChapter(id(old), key)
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
    val surviving = if (resume || (complete && absent.isNotEmpty() && arrivals.isNotEmpty())) {
        chapters.filter { url(it) in stored && url(it) !in disputed }.associate { row ->
            url(row) to ReleaseCandidate(url(row), name(row), number(row), groups(row), order(row), page?.invoke(row))
        }
    } else {
        emptyMap()
    }
    val listing = RemoteListing(
        type, owner, source, titleUrl, complete, absent, arrivals, disputed, conflicts, changes, surviving,
    )
    val plan = writer?.prepare(listing) ?: RemoteRefreshPlan(emptyList(), emptyList(), emptySet())
    return RemoteRefresh(writer, listing, plan, preserve, incomplete)
}

internal suspend fun <T> RemoteRefresh?.commitRefresh(write: suspend (Set<String>) -> T): T =
    if (this == null) write(emptySet()) else commit(write)
