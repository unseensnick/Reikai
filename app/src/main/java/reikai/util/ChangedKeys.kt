package reikai.util

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow

/**
 * Each key added or given a new value since the map this collector last saw; the first map it sees is where it
 * starts, and names nothing, unless it starts at [since]. Published as state rather than as one event per key, so a
 * burst conflates into one map and a collector that falls behind still gets every key it touched: no buffer bounds how
 * many there can be. A key dropped from the map is not named, since a collector that missed the map holding it could
 * not tell: a change its collectors must see is written as a new value, never as a removal.
 */
fun <K, V> StateFlow<Map<K, V>>.changedKeys(since: Map<K, V>? = null): Flow<K> = flow {
    var seen = since
    collect { now ->
        seen?.let { before -> now.forEach { (key, value) -> if (before[key] != value) emit(key) } }
        seen = now
    }
}
