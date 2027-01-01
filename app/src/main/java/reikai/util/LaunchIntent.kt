package reikai.util

import android.os.Bundle

/**
 * Whether an activity's own intent still waits to be acted on, kept over a recreation: the library can take a while to
 * open after an update, a file's provider a while to answer, and a rotation meanwhile must not drop what was shared.
 */
internal class LaunchIntent(saved: Bundle?) {
    // A state saved without the keys is from a build that did not wait
    private var waiting = if (saved?.getBoolean(HANDLED, true) == true) 0 else 1

    /** Whether the app is still being opened, by the intent the activity began with and none handed to it since. */
    var isLaunch = saved?.getBoolean(LAUNCHED, true) != true
        private set

    val isWaiting: Boolean get() = waiting > 0

    /** Set once the open library takes new intents one by one; until then only the newest one waits. */
    var isListening = false

    fun arrived() {
        waiting = if (isListening) waiting + 1 else 1
    }

    fun handled() {
        waiting--
        isLaunch = false
    }

    fun save(out: Bundle) {
        out.putBoolean(HANDLED, !isWaiting)
        out.putBoolean(LAUNCHED, !isLaunch)
    }

    private companion object {
        const val HANDLED = "launch_intent_handled"
        const val LAUNCHED = "launch_done"
    }
}
