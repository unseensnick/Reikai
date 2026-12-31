package reikai.presentation.details

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/** A merged list needs each source's own choices before it picks which copy to show. */
internal data class ScanlatorFilterState(
    val view: ScanlatorFilterView,
    val excludedById: Map<Long, Set<String>>,
)

internal fun observeScanlatorFilter(
    targets: List<Long>,
    available: (Long) -> Flow<Set<String>>,
    excluded: (Long) -> Flow<Set<String>>,
): Flow<ScanlatorFilterState> {
    val sources = targets.map { id ->
        combine(available(id), excluded(id)) { names, hidden -> Triple(id, names, hidden) }
    }
    return combine(sources) { rows ->
        val names = rows.associate { (id, groups, _) -> id to groups }
        val hidden = rows.associate { (id, _, groups) -> id to groups }
        ScanlatorFilterState(scanlatorFilterView(targets, names, hidden), hidden)
    }
}

internal suspend fun saveScanlatorFilter(
    targets: List<Long>,
    shown: Set<String>,
    chosen: Set<String>,
    read: suspend (Long) -> Set<String>,
    write: suspend (Long, Set<String>) -> Unit,
) {
    val current = targets.associateWith { read(it) }
    scanlatorWrites(targets, current, shown, chosen).forEach { (id, hidden) -> write(id, hidden) }
}

/** What the scanlator filter lists, and which of those it shows as hidden. */
data class ScanlatorFilterView(val available: Set<String>, val excluded: Set<String>)

/**
 * A scanlator is listed if any target has it, and shows as hidden only if every target that has it
 * hides it: one source still showing its chapters means the list still shows that scanlator.
 */
fun scanlatorFilterView(
    targets: List<Long>,
    availableById: Map<Long, Set<String>>,
    excludedById: Map<Long, Set<String>>,
): ScanlatorFilterView {
    val available = targets.flatMapTo(mutableSetOf()) { availableById[it].orEmpty() }
    val excluded = available.filterTo(mutableSetOf()) { scanlator ->
        targets.filter { scanlator in availableById[it].orEmpty() }.all { scanlator in excludedById[it].orEmpty() }
    }
    return ScanlatorFilterView(available, excluded)
}

/**
 * Each target's new hidden set after the dialog: its own, plus what was ticked, minus what was
 * unticked. Only the change is applied, so a scanlator one source hid on its own chip is not
 * spread to the others by saving under All. Targets whose set is unchanged are left out.
 */
fun scanlatorWrites(
    targets: List<Long>,
    excludedById: Map<Long, Set<String>>,
    shown: Set<String>,
    chosen: Set<String>,
): Map<Long, Set<String>> {
    val ticked = chosen - shown
    val unticked = shown - chosen
    return targets
        .associateWith { id -> excludedById[id].orEmpty() + ticked - unticked }
        .filter { (id, excluded) -> excluded != excludedById[id].orEmpty() }
}
