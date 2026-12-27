package reikai.domain.chapter

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.util.lang.withIOContext

/** Held for a whole change, the lookup of its chapters included. */
private val turns = Mutex()

/** Held only to read and write the set, never while waiting for anything else. */
private val writes = Mutex()

/** Rewrites this set of hidden chapter keys, one change at a time in the order asked, so none undoes another. */
suspend fun Preference<Set<String>>.changeHidden(change: (hidden: Set<String>) -> Set<String>) =
    turns.withLock { rewriteHidden(change) }

/**
 * [changeHidden] of the [keys] a user picked, on this scope, holding its place in the order from the moment it is
 * asked. Looking [keys] up may restitch the group, which rewrites the set itself ([rewriteHidden]).
 */
fun CoroutineScope.launchChangeHidden(
    hidden: Preference<Set<String>>,
    keys: suspend () -> Set<String>,
    change: (hidden: Set<String>, keys: Set<String>) -> Set<String>,
): Job = launch(start = CoroutineStart.UNDISPATCHED) {
    turns.withLock {
        val picked = keys()
        hidden.rewriteHidden { change(it, picked) }
    }
}

/** Rewrites the set without waiting for a turn, for a restitch, which a change waiting on its lookup may have begun. */
suspend fun Preference<Set<String>>.rewriteHidden(change: (hidden: Set<String>) -> Set<String>) =
    writes.withLock { withIOContext { setNow(change(get())) } }
