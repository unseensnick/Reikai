package reikai.translate

import kotlinx.coroutines.CancellationException

/**
 * Thrown before an engine request nobody wants any more, or one to a charging engine no tap agreed to ([notAgreed]): a
 * cancellation, so the catch-alls on the way up that pass cancellation through pass it too, while the job that started
 * the work catches it by its own type.
 */
class Stopped(val notAgreed: Boolean = false) :
    CancellationException(if (notAgreed) "No tap agreed to pay this engine" else "Nobody wants this chapter any more")
