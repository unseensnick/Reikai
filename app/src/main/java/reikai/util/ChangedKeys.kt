package reikai.util

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow

/**
 * Each key whose value was added, changed or removed since the map this collector last saw; the first map it sees is
 * where it starts, and names nothing. Published as state rather than as one event per key, so a burst conflates into
 * one map and a collector that falls behind still gets every key it touched: no buffer bounds how many there can be.
 */
fun <K, V> StateFlow<Map<K, V>>.changedKeys(): Flow<K> = flow {
    var seen: Map<K, V>? = null
    collect { now ->
        seen?.let { before ->
            now.forEach { (key, value) -> if (before[key] != value) emit(key) }
            before.keys.forEach { if (it !in now) emit(it) }
        }
        seen = now
    }
}
