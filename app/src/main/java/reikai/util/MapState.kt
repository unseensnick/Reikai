package reikai.util

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * A [StateFlow] view of this one, with [transform] applied on read and on emission, an equal value not emitted
 * again, as a [StateFlow] never does.
 *
 * Deliberately not `map { }.stateIn(scope)`: a browse adapter has no scope that ends when a row scrolls away, so
 * that piles up collectors for the life of the screen. Nothing is launched here, so the only collectors are the
 * readers. [transform] runs on every read, so keep it cheap and free of side effects.
 */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
fun <T, R> StateFlow<T>.mapState(transform: (T) -> R): StateFlow<R> = object : StateFlow<R> {
    override val value: R get() = transform(this@mapState.value)
    override val replayCache: List<R> get() = listOf(value)
    override suspend fun collect(collector: FlowCollector<R>): Nothing {
        this@mapState.map(transform).distinctUntilChanged().collect(collector)
        error("A StateFlow never completes")
    }
}
