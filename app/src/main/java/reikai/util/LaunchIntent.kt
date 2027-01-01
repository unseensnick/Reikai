package reikai.util

import android.content.Intent
import android.os.Bundle

/**
 * Whether the intent an activity was opened with still waits to be acted on. The library can take a while to open after
 * an update, and a rotation or fold during it recreates the activity, which then reads as no longer new.
 */
internal class LaunchIntent(saved: Bundle?) {
    // A state saved without the key is from a build that did not wait
    var isHandled = saved?.getBoolean(KEY, true) ?: false
        private set

    fun handled() {
        isHandled = true
    }

    fun save(out: Bundle) = out.putBoolean(KEY, isHandled)

    /** Whether [newer] takes the place of the one waiting: opening the app again must not drop what was shared to it. */
    fun yieldsTo(newer: Intent): Boolean = !isHandled && !newer.isLauncherIntent()

    private companion object {
        const val KEY = "launch_intent_handled"
    }
}
