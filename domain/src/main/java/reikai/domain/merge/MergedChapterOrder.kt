package reikai.domain.merge

import reikai.domain.chapter.ChapterCandidates
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.isApart
import reikai.util.DisjointSet
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.math.abs

/**
 * [merged] with each chapter's source order overwritten by its merged position, the only order
 * comparable across sources: each source numbered its own list, and a sort on those interleaves them.
 * The chapters are copies, so nothing persists.
 */
fun <T> stampedReadingOrder(merged: List<T>, restamp: (T, Long) -> T): List<T> =
    merged.mapIndexed { position, chapter -> restamp(chapter, position.toLong()) }

/**
 * Places several sources' chapters into one reading order, Komikku's `dedupeByPriority` shape.
 *
 * Neither key a chapter carries is comparable across sources: its number is whatever that site
 * counted, often a position, and its source order indexes its own list. So the order is built as the
 * sources are stitched rather than by sorting the pooled result. Each source is walked in its own
 * order: a chapter an earlier one already placed moves the cursor to it, a new one lands after it.
 *
 * @property isTitle whether an identity is a chapter's own title, which a run pairing folds into a
 *   different one only where [isSameTitle] says the two are one. Only novels key on titles; manga keys
 *   numbers only and defers nothing.
 * @property boundsBackwardMatch whether a title match behind the cursor that this source already
 *   supplied is refused, as a source repeating a title cannot be a second copy of its own chapter. A
 *   repeated number still collapses, as a manga scanlator variant does.
 * @property boundsForwardMatch whether a title match ahead of the cursor is refused when this source
 *   repeats that title further down its list, nearer to the match. Needs [startSource]'s chapters.
 * @property numberOf the chapter number a chapter's own name shows, or null. It pairs a run that does
 *   not correspond by position, for as long as nothing says the two sources count differently.
 * @property volumeOf the volume a chapter's own name shows, or null. Two different ones never pair, by
 *   identity or in a run.
 * @property isCorrected whether [numberOf] is the user's own word for a chapter, which holds however its
 *   source counts.
 * @property isSameTitle whether two titles that differ are one, spelled differently. Manga keys hold no title, so
 *   only novels answer it. [isRespelled] says when it is asked.
 * @property areTwoTitles whether a source of the group shows two titles to be two chapters, however close they are.
 * @property markOf the user's own word on which chapters are copies, which outranks every rule here.
 */
class MergedChapterOrder<T>(
    private val isTitle: (key: Any) -> Boolean = { false },
    private val boundsBackwardMatch: Boolean = false,
    private val boundsForwardMatch: Boolean = false,
    private val numberOf: (T) -> Double? = { null },
    private val volumeOf: (T) -> Double? = { null },
    private val isCorrected: (T) -> Boolean = { false },
    private val isSameTitle: (T, T) -> Boolean = { _, _ -> false },
    private val areTwoTitles: (T, T) -> Boolean = { _, _ -> false },
    private val markOf: (T) -> CopyMark? = { null },
    private val candidates: ChapterCandidates<T>? = null,
    private val keyOf: (T) -> Any?,
) {

    /** A chapter with the identity it was placed under. Held rather than recomputed: [keyOf]
     *  normalizes a chapter title, and the search below would otherwise redo that for every placed
     *  chapter on every lookup, which is quadratic in the group's size. [number] is null when the
     *  source that placed it counts differently from the sources before it, [extra], [byPosition] and
     *  [ownCount] are that source's [extras], [numbersByPosition] and [countedInVolume]. */
    private class Placed<T>(
        val key: Any?,
        val item: T,
        val number: Double?,
        val extra: Boolean,
        val byPosition: Boolean,
        val ownCount: Boolean,
    ) {
        /** The titled chapters folded into this one by their number, untitled or spelled differently, by title: a
         *  later source's copy finds it by any of them rather than by a number that source may count differently. */
        val folded = HashMap<Any, T>(0)
        val members = mutableListOf<T>()
        var position = 0

        fun isNamed(other: Any): Boolean = key == other || other in folded
    }

    // Keep a gap at the last insertion. A run inserted before another source's rows should
    // neither shift every row on each insert nor force the name index to be rebuilt.
    private class Rows<T> : AbstractList<Placed<T>>() {
        private val before = ArrayList<Placed<T>>()
        private val after = ArrayList<Placed<T>>()

        override val size get() = before.size + after.size

        override fun get(index: Int) = if (index < before.size) before[index] else after[lastIndex - index]

        // Rows after the gap count backwards from the end, so their offsets survive an insert.
        fun position(row: Placed<T>) = if (row.position < 0) size + row.position else row.position

        fun add(index: Int, row: Placed<T>) {
            moveGap(index)
            row.position = index
            before.add(row)
        }

        private fun moveGap(index: Int) {
            while (before.size > index) {
                val row = before.removeAt(before.lastIndex)
                row.position = -after.size - 1
                after.add(row)
            }
            while (before.size < index) {
                val row = after.removeAt(after.lastIndex)
                row.position = before.size
                before.add(row)
            }
        }

        fun moveHeadToEnd(count: Int) {
            if (count == 0 || count == size) return
            moveGap(size)
            Collections.rotate(before, -count)
            before.forEachIndexed { index, row -> row.position = index }
        }
    }

    private val order = Rows<T>()
    private val rowsByKey = HashMap<Any, MutableList<Placed<T>>>()

    /** Where the last chapter this source contributed or matched sits. */
    private var cursor = -1

    /** How many chapters this source placed. Until it matches one an earlier source placed, they are
     *  exactly the head of [order], since it started from the top. */
    private var placedBySource = 0

    private var anchored = false

    /** The placed chapters this source placed or matched by identity or number. A run paired by count is left
     *  out, but for a chapter that gave the row its title: it is a guess from position, which a real title match behind
     *  it must still be able to win. */
    private val supplied = HashSet<Placed<T>>()

    /** Which source, in walk order, each chapter in [order] or [copies] came from. */
    private val sourceOf = IdentityHashMap<T, Int>()
    private var source = 0

    /** The placed chapters that hold a [CopyMark.NeverSkip] of this source, which no other chapter of it joins. */
    private val closedToSource = HashSet<Placed<T>>()

    /** How far down this source's own list each of its titled chapters next repeats its title. */
    private val nextNamesake = IdentityHashMap<T, Int>()

    /** How far apart this source and the order number the chapter they last matched on, null when either
     *  shows none or one is a part ("12.1"), which says nothing about how the rest are counted. */
    private var anchorOffset: Double? = null

    /** The last number this source showed, past any chapter showing none. */
    private var lastNumber: Double? = null

    /** Whether the last title both number shows them counting differently. A match on a number alone is
     *  no evidence either way, so it does not change this. */
    private var countsApart = false

    /** This source's chapters when every name in its list shows exactly its place in it, but the [isCorrected]
     *  ones. A site that names a chapter by its place counts a prologue as "Chapter 1", so past an extra chapter
     *  in the other list such a number says nothing, until a shared title shows the two still agree. */
    private val numbersByPosition: MutableSet<T> = Collections.newSetFromMap(IdentityHashMap())

    /** This source's chapters that take a place in its list but no whole number of their own. */
    private val extras: MutableSet<T> = Collections.newSetFromMap(IdentityHashMap())

    /** This source's chapters past volume 1, where it starts counting again in each volume: one of them is a
     *  chapter 1, or shows a number another volume, or a chapter showing none, has too. */
    private val countedInVolume: MutableSet<T> = Collections.newSetFromMap(IdentityHashMap())

    /** Whether the walk has passed an extra chapter in the order, or in this source's own list, since
     *  a shared title last showed the two agreeing. */
    private var passedPlacedExtra = false
    private var passedOwnExtra = false

    /** Chapters this source offered that match nothing yet, waiting on the next one that does. */
    private val deferred = mutableListOf<T>()

    /** Each source's own copy of a chapter another source already placed, paired with that chapter.
     *  The merged list shows one of them; everything that has to count the group once needs the rest. */
    private val copies = mutableListOf<Pair<T, T>>()

    /** Call before walking each source, so it starts placing from the top again. */
    fun startSource(chapters: List<T> = emptyList()) {
        finishSource()
        source += 1
        cursor = -1
        placedBySource = 0
        anchored = false
        anchorOffset = null
        lastNumber = null
        countsApart = false
        passedPlacedExtra = false
        passedOwnExtra = false
        readNumbering(chapters)
        supplied.clear()
        closedToSource.clear()
        nextNamesake.clear()
        if (boundsForwardMatch) {
            val laterIndex = HashMap<Any, Int>()
            for (index in chapters.indices.reversed()) {
                val key = keyOf(chapters[index])?.takeIf(::titled) ?: continue
                laterIndex[key]?.let { nextNamesake[chapters[index]] = it - index }
                laterIndex[key] = index
            }
        }
    }

    private fun readNumbering(chapters: List<T>) {
        val numbers = chapters.map(numberOf)
        numbersByPosition.clear()
        val placed = chapters.filterIndexed { index, chapter -> !isCorrected(chapter) && numbers[index] == index + 1.0 }
        if (placed.size + chapters.count(isCorrected) == chapters.size) numbersByPosition += placed
        extras.clear()
        val seen = HashSet<Double>()
        chapters.forEachIndexed { index, chapter ->
            val number = numbers[index]
            if (number == null || number < 1 || number % 1 != 0.0 || !seen.add(number)) extras += chapter
        }
        countedInVolume.clear()
        val volumes = chapters.map(volumeOf)
        // A corrected number is the series' own, whatever its source counts in.
        val uncorrected = chapters.indices.filterNot { isCorrected(chapters[it]) }
        val laterVolumes = uncorrected.filter { (volumes[it] ?: 1.0) > 1 }
        if (laterVolumes.isEmpty()) return
        // Compare each occurrence with one representative. Rechecking the entire list for every
        // copy of the same number in one volume makes a repeated release quadratic.
        val startsOver = uncorrected.groupBy { numbers[it] }.any { (number, rows) ->
            number != null && rows.any { (volumes[it] ?: 1.0) > 1 } &&
                (number <= 1 || rows.any { volumes[it] != volumes[rows.first()] })
        }
        if (startsOver) laterVolumes.mapTo(countedInVolume) { chapters[it] }
    }

    /**
     * Where an already-placed chapter shares [item]'s identity, or -1 when none does. One identity
     * can sit in the order several times (a per-volume "Afterword" normalizes to one title), so the
     * copy this source means is the first one past its cursor; only when none lies ahead, or
     * [laterNamesakeTakes] it, is it the nearest one behind. Taking the first in the whole order
     * filed a later volume's copy under the earliest and dragged the cursor back to it.
     */
    fun positionOf(item: T): Int {
        val key = identityOf(item) ?: return -1
        if (markOf(item).isApart || candidates?.eligible(item, titled(key)) == false) return -1
        val rows = rowsByKey[key] ?: return -1
        var ahead = order.size
        var behind = -1
        for (row in rows) {
            val at = order.position(row)
            if (at > cursor) {
                if (at < ahead && mayName(key, item, row)) ahead = at
            } else if (at > behind && mayName(key, item, row)) {
                behind = at
            }
        }
        if (ahead < order.size && !laterNamesakeTakes(item, ahead, rows)) return ahead
        if (behind < 0 || (boundsBackwardMatch && titled(key) && order[behind] in supplied)) return -1
        return behind
    }

    /**
     * Whether this source's own next copy of [item]'s title, further down its list, is the one the
     * chapter at [ahead] belongs to: the order holds that title only once past the cursor, and the
     * later copy would land nearer to it than the cursor sits. A source repeating a title hundreds of
     * chapters apart otherwise filed its early copy under the late chapter.
     */
    private fun laterNamesakeTakes(item: T, ahead: Int, rows: List<Placed<T>>): Boolean {
        val gap = nextNamesake[item] ?: return false
        return abs(cursor + gap - ahead) < ahead - cursor && rows.none { order.position(it) > ahead }
    }

    private fun addCopy(item: T, row: Placed<T>) {
        row.members += item
        copies += item to row.item
        settle(item, row)
    }

    private fun settle(item: T, row: Placed<T>) {
        sourceOf[item] = source
        if (markOf(item) == CopyMark.NeverSkip) closedToSource += row
    }

    /** Whether the user's marks leave it to the rules here to match [item] with [row]. */
    private fun marksAllow(item: T, row: Placed<T>): Boolean {
        val mark = markOf(item)
        if (mark.isApart || markOf(row.item).isApart) return false
        if (row in closedToSource || (mark == CopyMark.NeverSkip && row in supplied)) return false
        // An accepted copy must not turn an ambiguous representative into a bridge to a conflicting third one.
        val anchoredTitle = keyOf(item)?.let { titled(it) && row.isNamed(it) } == true
        val index = candidates ?: return true
        return index.compatible(item, row.item, anchoredTitle) &&
            row.members.all { index.compatible(item, it, anchoredTitle) }
    }

    /** Folds the deferred run into [rows], pair by pair, placing after its row a chapter the user keeps from it.
     *  Returns how many were placed. */
    private fun foldRun(rows: List<Placed<T>>): Int {
        val held = deferred.toList()
        clearDeferred()
        var placed = 0
        held.forEachIndexed { position, item ->
            if (marksAllow(item, rows[position])) {
                addCopy(item, rows[position])
                // Named by it from here on, so this source repeating the title later is not a second copy of the chapter
                if (titled(keyOf(item))) supplied += rows[position]
                foldTitle(item, rows[position])
            } else {
                placed += 1
                placeAt(cursor + 1 + position + placed, item)
            }
        }
        return placed
    }

    /**
     * [item] is this source's copy of the chapter already sitting at [index], which [positionOf]
     * found, so the walk continues from there. That closes any run of deferred chapters since the
     * last one. When this source offered exactly as many as the order already holds between the two,
     * and nothing in the names speaks against it ([runMatchesByPosition]), they are the same chapters
     * seen twice, so they become copies too. Otherwise the runs do not correspond row by row, and only
     * the chapters showing the same number pair ([placeDeferred]).
     */
    fun followTo(index: Int, item: T) {
        val match = order[index]
        // A match inside this source's own head run is a repeated identity of its own, no anchor.
        if (index >= placedBySource) anchored = true
        val number = numberOf(item)
        val offset = offsetOf(number, match.number)?.takeIf { it % 1 == 0.0 }
        val apartBefore = countsApart
        val byTitle = titled(keyOf(item))
        val agrees = byTitle && offset == 0.0
        if (byTitle && offset != null) countsApart = !agrees
        val numbering = when {
            apartBefore || countsApart -> Numbering.APART
            agrees -> Numbering.SHARED
            else -> Numbering.UNPROVEN
        }
        if (index > cursor) {
            val rows = order.subList(cursor + 1, index).toList()
            if (runMatchesByPosition(rows, offset)) {
                cursor = index + foldRun(rows)
            } else {
                cursor = index + placeDeferred(rows, numbering, closedInStep = numbering == Numbering.SHARED)
            }
            passedPlacedExtra = passedPlacedExtra || match.extra || rows.any { it.extra }
        } else {
            // The match lies behind the run, which is then as open as one nothing closes.
            placeDeferred(restOfOrder(), numbering)
            cursor = index
        }
        if (agrees) {
            passedPlacedExtra = false
            passedOwnExtra = false
        } else if (item in extras) {
            passedOwnExtra = true
        }
        addCopy(item, match)
        supplied += match
        anchorOffset = offset
        lastNumber = number ?: lastNumber
    }

    /** A chapter no identity places: none of its own, or one nothing placed yet shares. Where it
     *  belongs is only knowable once the next matched one arrives, so the decision waits for [followTo]. */
    fun defer(item: T) {
        deferred.add(item)
    }

    fun place(item: T) {
        cursor += 1
        placeAt(cursor, item)
    }

    private fun placeAt(index: Int, item: T) {
        placedBySource += 1
        val key = identityOf(item)
        val placed = Placed(
            key,
            item,
            numberOf(item).takeUnless { countsApart && !isCorrected(item) },
            item in extras,
            item in numbersByPosition,
            item in countedInVolume,
        )
        order.add(index, placed)
        supplied += placed
        if (key != null) rowsByKey.getOrPut(key) { ArrayList(1) }.add(placed)
        settle(item, placed)
    }

    /**
     * The deferred run is [rows], the chapters already placed up to the match that closes it, seen
     * again: as many, no pair that [mayPair] refuses, and every pair that shows numbers as far apart as
     * the matches around the run ([closingOffset] at its end). Two sources each missing a different
     * chapter offer equal runs that slip out of step in between. Pairs that all show one number need only
     * one of those matches to agree, since a source may skip a number at the other.
     */
    private fun runMatchesByPosition(rows: List<Placed<T>>, closingOffset: Double?): Boolean {
        if (deferred.size != rows.size || rows.isEmpty()) return false
        // Two gaps of equal length can conceal different chapters. Require affirmative evidence for each pair.
        if (rows.indices.any { numberOf(deferred[it]) == null || rows[it].number == null }) return false
        val around = listOf(anchorOffset, closingOffset)
        val offsets = rows.indices.map { offsetOf(numberOf(deferred[it]), rows[it].number) }
        val inStep = (offsets.all { it == 0.0 } && 0.0 in around) ||
            (around + offsets).filterNotNull().distinct().size <= 1
        // A chapter the user keeps separate no longer closes the run at its own title, yet still holds its place in it.
        return inStep && rows.indices.all { mayPair(deferred[it], rows[it]) || !marksAllow(deferred[it], rows[it]) }
    }

    /** Whether nothing in the two names says they are different chapters: two titles, or two volumes. */
    private fun mayPair(held: T, row: Placed<T>): Boolean {
        if (titled(keyOf(held)) && (titled(row.key) || row.folded.isNotEmpty())) return false
        return sameVolume(held, row)
    }

    /** Whether the volumes the two names show, if both do, are one. */
    private fun sameVolume(item: T, row: Placed<T>): Boolean {
        val volume = volumeOf(item) ?: return true
        return (volumeOf(row.item) ?: volume) == volume
    }

    private fun mayName(key: Any, item: T, row: Placed<T>): Boolean =
        marksAllow(item, row) && sameVolume(item, row) && (titled(key) || sameCount(item, row))

    /** Whether one number can mean one chapter in both names. "Vol. 2 Chapter 5" of a source that starts over in
     *  each volume is not the "Chapter 5" of one that shows no volume, and may be its chapter 40. */
    private fun sameCount(item: T, row: Placed<T>): Boolean =
        !((item in countedInVolume && volumeOf(row.item) == null) || (row.ownCount && volumeOf(item) == null))

    private fun offsetOf(number: Double?, placed: Double?): Double? =
        if (number == null || placed == null) null else number - placed

    /** What [item] is found by. A number names nothing while this source counts apart from the order. */
    private fun identityOf(item: T): Any? = keyOf(item)?.takeIf { !countsApart || titled(it) || isCorrected(item) }

    private fun titled(key: Any?): Boolean = key != null && isTitle(key)

    fun result(): Stitched<T> {
        finishSource()
        return joinGroups()
    }

    /**
     * Puts every member of a [CopyMark.Group] on one row, the one its highest-ranked source shows, after a walk that
     * placed each as if unjoined. What the rules matched to a member by itself holds where the group joins one source's
     * own chapters. Where it joins two sources' the user says their numbers disagree, so a member leaves the unmarked
     * chapter it was filed under, and one filed under a member that moves stays behind: either would
     * be hidden with it.
     */
    private fun joinGroups(): Stitched<T> {
        val shown = order.map { it.item }
        // Without an explicit join the walk already emitted every copy in source order.
        if (shown.none { groupOf(it) != null } && copies.none { groupOf(it.first) != null }) {
            return Stitched(shown, copies.toList())
        }
        val rowOf = IdentityHashMap<T, Int>()
        shown.forEachIndexed { row, item -> rowOf[item] = row }
        val rowOfGroup = HashMap<Long, Int>()
        val sourcesOfGroup = HashMap<Long, MutableSet<Int>>()
        val joined = DisjointSet<Int>()
        shown.forEachIndexed { row, item ->
            val group = groupOf(item) ?: return@forEachIndexed
            rowOfGroup.putIfAbsent(group, row)?.let { joined.union(it, row) }
            sourcesOfGroup.getOrPut(group, ::HashSet) += sourceOf.getValue(item)
        }
        val filed = HashSet<Long>()
        for ((copy, of) in copies) {
            val group = groupOf(copy)?.takeIf { it != groupOf(of) } ?: continue
            val row = rowOfGroup.putIfAbsent(group, rowOf.getValue(of)) ?: continue
            // Only the first one filed: a second is another chapter the user never joined.
            if (sourcesOfGroup[group] == setOf(sourceOf.getValue(copy)) && filed.add(group)) {
                joined.union(row, rowOf.getValue(of))
            }
        }
        val leadOf = HashMap<Int, Int>()
        shown.indices.groupBy(joined::find).values.forEach { rows ->
            val lead = rows.minWith(compareBy({ sourceOf.getValue(shown[it]) }, { it }))
            rows.forEach { leadOf[it] = lead }
        }

        // What a moved member leaves behind at its old row, the first of them showing there.
        val left = HashMap<Int, T>()
        val pairs = shown.indices.filter { leadOf[it] != it }.mapTo(mutableListOf()) {
            shown[it] to shown[leadOf.getValue(it)]
        }
        for ((copy, of) in copies) {
            val group = groupOf(copy)
            val row = group?.let(rowOfGroup::getValue) ?: rowOf.getValue(of)
            val moved = groupOf(shown[row]).takeIf { leadOf[row] != row }
            val staysBehind = moved != null && moved != group && sourcesOfGroup.getValue(moved).size > 1
            val lead = if (staysBehind) left.getOrPut(row) { copy } else shown[leadOf.getValue(row)]
            if (lead !== copy) pairs += copy to lead
        }
        val merged = shown.indices.mapNotNull { if (leadOf[it] == it) shown[it] else left[it] }
        return Stitched(merged, pairs.sortedBy { (copy, _) -> sourceOf.getValue(copy) })
    }

    private fun groupOf(item: T): Long? = (markOf(item) as? CopyMark.Group)?.key

    /**
     * A source that matched nothing an earlier one placed has no position against them, and starting
     * from the top would bury the trunk's first chapter under its whole run, so the run moves to the
     * end of the walk: after the trunk for novels, which walk oldest first, and at the older end for
     * manga, whose sources mostly list newest first. The trunk's own run is the whole order, a no-op.
     */
    private fun finishSource() {
        placeDeferred(restOfOrder(), if (countsApart) Numbering.APART else Numbering.UNPROVEN)
        if (!anchored) order.moveHeadToEnd(placedBySource)
    }

    /** Everything placed past the cursor, copied only when a run is waiting to be compared with it. */
    private fun restOfOrder(): List<Placed<T>> = if (deferred.isEmpty()) emptyList() else order.drop(cursor + 1)

    /**
     * Empties the deferred run into the order past the cursor, where [rows] sit. A chapter showing the
     * number exactly one of [rows] shows is that chapter's copy, as far as [numbering] allows; every
     * other one is placed after the chapter this source had before it. [closedInStep] is whether the chapter
     * past the run shares its title and number with the order. Returns how many were placed.
     */
    private fun placeDeferred(rows: List<Placed<T>>, numbering: Numbering, closedInStep: Boolean = false): Int {
        if (deferred.isEmpty()) return 0
        val rowOf = rowsByNumber(rows, numbering, closedInStep)
        val kept = mutableListOf<Pair<Int, T>>()
        var after = 0
        for (held in deferred) {
            val row = rowOf[held]
            if (row == null) {
                kept += after to held
                continue
            }
            anchored = true
            addCopy(held, rows[row])
            supplied += rows[row]
            foldTitle(held, rows[row])
            after = row + 1
        }
        clearDeferred()
        // A source listing two chapters the other way round steps back, and an insert shifts what follows.
        kept.sortBy { it.first }
        var placed = 0
        for ((row, held) in kept) {
            placeAt(cursor + 1 + row + placed, held)
            placed += 1
        }
        return placed
    }

    private fun foldTitle(held: T, row: Placed<T>) {
        val title = keyOf(held)?.takeIf(::titled) ?: return
        if (row.folded.putIfAbsent(title, held) == null && row.key != title) {
            rowsByKey.getOrPut(title) { ArrayList(1) }.add(row)
        }
    }

    private fun clearDeferred() {
        passedOwnExtra = passedOwnExtra || deferred.any { it in extras }
        lastNumber = deferred.mapNotNull(numberOf).lastOrNull() ?: lastNumber
        deferred.clear()
    }

    /** Which of [rows] each deferred chapter shows the number of. None pair where either side starts
     *  counting again, nor a chapter this source already supplied, nor two that [mayPair] refuses, unless a run
     *  [closedInStep] holds them as one title [isRespelled]. Past an extra chapter, a number that is only a place
     *  in a list pairs only when [numbering] is known to be shared, and none pairs while the two count apart but
     *  one the user corrected: a correction to the other side's chapter is in that side's count, where this number
     *  means another chapter. */
    private fun rowsByNumber(rows: List<Placed<T>>, numbering: Numbering, closedInStep: Boolean): Map<T, Int> {
        if (numbering == Numbering.APART && deferred.none(isCorrected)) return emptyMap()
        val heldNumbers = deferred.map(numberOf)
        val rowNumbers = rows.map { it.number }
        val from = (cursor downTo 0).firstNotNullOfOrNull { order[it].number }
        if (restarts(heldNumbers, lastNumber) || restarts(rowNumbers, from)) return emptyMap()
        val proven = numbering == Numbering.SHARED
        val extraRow = if (passedPlacedExtra) -1 else rows.indexOfFirst { it.extra }.orEnd()
        val extraHeld = if (passedOwnExtra) -1 else deferred.indexOfFirst { it in extras }.orEnd()
        val rowOf = shownOnce(rowNumbers)
        val pairs = IdentityHashMap<T, Int>()
        for ((number, at) in shownOnce(heldNumbers)) {
            val row = rowOf[number] ?: continue
            val held = deferred[at]
            val onlyPlaces = (held in numbersByPosition && row > extraRow) || (rows[row].byPosition && at > extraHeld)
            if (((onlyPlaces && !proven) || numbering == Numbering.APART) && !isCorrected(held)) continue
            if (rows[row] in supplied || !marksAllow(held, rows[row])) continue
            if (!mayPair(held, rows[row]) && !(closedInStep && isRespelled(at, rows, row))) continue
            if (!sameCount(held, rows[row])) continue
            pairs[held] = row
        }
        return pairs
    }

    /**
     * Whether the deferred chapter at [at] and [rows]' one at [row] carry one title in two spellings. Refused when a
     * chapter beside either is as close, since a source that lacks one of two such titles is a place out there. Asked
     * only of a run a shared title closes in step: past the last one nothing would show the source counting apart.
     */
    private fun isRespelled(at: Int, rows: List<Placed<T>>, row: Int): Boolean {
        if (!sameVolume(deferred[at], rows[row]) || !hasTitleOf(deferred[at], rows[row])) return false
        return besides.none { step ->
            rows.getOrNull(row + step)?.let { hasTitleOf(deferred[at], it) } == true ||
                deferred.getOrNull(at + step)?.let { hasTitleOf(it, rows[row]) } == true
        }
    }

    /** By any title on the row, unless another there is a second chapter: a middle spelling can be close to both. */
    private fun hasTitleOf(held: T, row: Placed<T>): Boolean {
        val titles = row.folded.values + row.item
        return titles.any { isSameTitle(held, it) } && titles.none { areTwoTitles(held, it) }
    }

    private fun Int.orEnd(): Int = if (this < 0) Int.MAX_VALUE else this

    /** Each number only one chapter of a run shows, with where in the run it is. */
    private fun shownOnce(numbers: List<Double?>): Map<Double, Int> =
        numbers.indices.filter { numbers[it] != null }.groupBy { numbers[it]!! }
            .filterValues { it.size == 1 }.mapValues { it.value.single() }

    /** Whether a run counts a new volume from the start, so one number names several chapters: two
     *  chapters running show numbers at or below [from] or already shown. One alone is a repost. */
    private fun restarts(numbers: List<Double?>, from: Double?): Boolean {
        val seen = HashSet<Double>()
        var previous: Double? = null
        var previousAgain = false
        for (number in numbers) {
            // Parts of one chapter share its number.
            if (number == null || number == previous) continue
            previous = number
            val again = !seen.add(number) || (from != null && number <= from)
            if (again && previousAgain) return true
            previousAgain = again
        }
        return false
    }

    /** The places [isRespelled] looks at on either side. */
    private val besides = listOf(-2, -1, 1, 2)

    /** What the titles around a run say about the numbers both sides show: a shared title carries one
     *  number in both, two different ones, or there is no such title. */
    private enum class Numbering { SHARED, APART, UNPROVEN }

    /**
     * The stitch's full answer. [merged] is the reading order, one chapter per row. [copies] pairs
     * each other source's copy of one of those chapters with the chapter itself; a chapter the stitch
     * dropped outright appears in neither, so a caller holding the input can tell the two apart.
     */
    class Stitched<T>(val merged: List<T>, val copies: List<Pair<T, T>>) {

        /**
         * Which merged chapter each input chapter belongs to, the shown chapter first and the other
         * sources' copies after it in the order they were walked, which is trunk order. A chapter the
         * stitch dropped is absent. One assembly for both content types, since only reading an id off
         * a chapter is per type.
         */
        fun units(id: (T) -> Long): List<ChapterUnit> {
            val positions = merged.withIndex().associate { (position, item) -> id(item) to position }
            val shown = merged.mapIndexed { position, item -> ChapterUnit(id(item), position, 0) }
            val copyOrders = HashMap<Int, Int>()
            return shown + copies.mapNotNull { (copy, of) ->
                positions[id(of)]?.let { unit ->
                    val order = (copyOrders[unit] ?: 0) + 1
                    copyOrders[unit] = order
                    ChapterUnit(id(copy), unit, order)
                }
            }
        }
    }
}
