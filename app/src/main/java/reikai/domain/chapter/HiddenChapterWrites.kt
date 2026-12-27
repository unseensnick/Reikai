package reikai.domain.chapter

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.util.lang.withIOContext

private val writes = Mutex()

/** Rewrites this set of hidden chapter keys, one change at a time in the order asked, so none undoes another. */
suspend fun Preference<Set<String>>.changeHidden(change: suspend (hidden: Set<String>) -> Set<String>) =
    writes.withLock { withIOContext { set(change(get())) } }

/** [changeHidden] on this scope, holding its place in the order from the moment it is asked. */
fun CoroutineScope.launchChangeHidden(
    hidden: Preference<Set<String>>,
    change: suspend (hidden: Set<String>) -> Set<String>,
): Job = launch(start = CoroutineStart.UNDISPATCHED) { hidden.changeHidden(change) }
