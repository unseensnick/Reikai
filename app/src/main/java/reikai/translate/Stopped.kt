package reikai.translate

import kotlinx.coroutines.CancellationException

/**
 * Thrown before an engine request nobody wants any more: a cancellation, so the catch-alls on the way up that pass
 * cancellation through pass it too, while the job that started the work catches it by its own type.
 */
class Stopped : CancellationException("Nobody wants this chapter any more")
