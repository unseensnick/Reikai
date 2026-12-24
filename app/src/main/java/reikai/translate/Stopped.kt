package reikai.translate

import kotlinx.coroutines.CancellationException

/**
 * Thrown before an engine request nobody wants any more, or one to a charging engine no tap agreed to ([notAgreed]): a
 * cancellation, so the catch-alls on the way up that pass cancellation through pass it too, while the job that started
 * the work catches it by its own type. One [cutOff] was agreed to and is wanted, but its engine is asked nothing more
 * under its tap ([TapRecord]): that is the engine's failure, never a chapter waiting for a tap or to be run again.
 */
class Stopped(val notAgreed: Boolean = false, val cutOff: Boolean = false) :
    CancellationException(
        when {
            notAgreed -> "No tap agreed to pay this engine"
            cutOff -> "This engine's answers keep running to their cap"
            else -> "Nobody wants this chapter any more"
        },
    )
