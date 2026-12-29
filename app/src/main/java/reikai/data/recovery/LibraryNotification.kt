package reikai.data.recovery

import android.content.Intent
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

// Categories participate in PendingIntent identity. Updating a new notification's extras must
// never retarget a pending tap from a different database generation.
private const val ORIGINAL = "reikai.library.original"

internal fun Intent.forCurrentLibrary(): Intent = addCategory(DatabaseRecovery.queueStore(ORIGINAL))

internal fun Intent.libraryGeneration(): String? = categories?.firstOrNull { it.startsWith("reikai.library.") }

internal fun Intent.targetsCurrentLibrary(
    current: String = DatabaseRecovery.queueStore(ORIGINAL),
    notification: Boolean = false,
): Boolean {
    val key = libraryGeneration()
    // Ordinary activity launches have no category. Broadcasts from older builds belong to the original.
    return if (key == null) !notification || current == ORIGINAL else key == current
}

// A normal cold check can finish while the broadcast is alive. A decision needs the user's
// attention and can switch libraries. Never replay work after that decision.
internal suspend fun Intent.awaitLibrary(
    state: StateFlow<RecoveryStartup.State> = RecoveryStartup.state,
): Boolean {
    val result = withTimeoutOrNull(6_000) { state.first { it !is RecoveryStartup.State.Preparing } }
    return result === RecoveryStartup.State.Ready && targetsCurrentLibrary(notification = true)
}
