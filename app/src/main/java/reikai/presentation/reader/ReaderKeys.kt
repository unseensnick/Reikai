package reikai.presentation.reader

import android.view.KeyEvent
import eu.kanade.tachiyomi.ui.reader.viewer.ViewerNavigation.Action

/**
 * The keyboard map every viewport reads for the keys other than volume (upstream's, from Mihon's
 * ReaderActivity): the arrows run the way the pages do, so right goes back in an [rtl] book, and with
 * Ctrl they read on or back whichever way the pages run. A key acts on its release, and one held in a
 * viewport that scrolls is the engine's ([HeldKeys]); its press is taken too, so focus never moves under
 * the reader. A [held] page (a novel's resume
 * veil) takes the key and does nothing, as it does a touch. False for a key it leaves alone.
 */
fun handleReaderKey(event: KeyEvent, rtl: Boolean, held: Boolean, perform: (Action) -> Unit): Boolean {
    val action = readerKeyAction(event, rtl) ?: return false
    if (event.action == KeyEvent.ACTION_UP && !held) perform(action)
    return true
}

private fun readerKeyAction(event: KeyEvent, rtl: Boolean): Action? {
    val ctrl = event.metaState and KeyEvent.META_CTRL_ON != 0
    return when (event.keyCode) {
        KeyEvent.KEYCODE_DPAD_RIGHT -> if (rtl && !ctrl) Action.BACKWARD else Action.FORWARD
        KeyEvent.KEYCODE_DPAD_LEFT -> if (rtl && !ctrl) Action.FORWARD else Action.BACKWARD
        KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> Action.FORWARD
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PAGE_UP -> Action.BACKWARD
        KeyEvent.KEYCODE_MENU -> Action.MENU
        else -> null
    }
}

/**
 * Which way [event]'s key reads, for both readers: 1 on, -1 back, 0 for a key that moves nothing. A
 * volume key counts only while [volumeActive], and reads on by [volumeKeyReadsOn].
 */
fun readerKeyDirection(event: KeyEvent, rtl: Boolean, volumeActive: Boolean, volumeInverted: Boolean): Int {
    if (NovelVolumeKeys.isVolumeKey(event.keyCode)) {
        if (!volumeActive) return 0
        return if (volumeKeyReadsOn(event.keyCode, volumeInverted)) 1 else -1
    }
    return when (readerKeyAction(event, rtl)) {
        Action.FORWARD -> 1
        Action.BACKWARD -> -1
        Action.MENU, null -> 0
    }
}

/**
 * A key held down in a scrolling reader. Android repeats the press while it is held: the first repeat
 * starts a hold and each one after reports it, and the release that ends a hold is taken too, so a hold
 * never also does what a single press does. A press with no repeat is left to the viewport.
 */
class HeldKeys {
    private var heldKeyCode = NONE

    /**
     * True when [event] belonged to a hold, which then needs nothing else. [direction] is the key's, by
     * [readerKeyDirection]; the held key's own release ends the hold whatever it reads by then.
     */
    fun take(event: KeyEvent, direction: Int, onRepeat: (Int) -> Unit, onRelease: () -> Unit): Boolean {
        if (event.action == KeyEvent.ACTION_UP) {
            if (event.keyCode != heldKeyCode) return false
            heldKeyCode = NONE
            onRelease()
            return true
        }
        if (event.repeatCount == 0) {
            // A key let go while the reader lost focus never came up, so a fresh press starts over.
            cancel(onRelease)
            return false
        }
        if (direction == 0) return false
        heldKeyCode = event.keyCode
        onRepeat(direction)
        return true
    }

    /** Ends a hold whose release will not arrive, such as one under a viewport being replaced. */
    fun cancel(onRelease: () -> Unit) {
        if (heldKeyCode == NONE) return
        heldKeyCode = NONE
        onRelease()
    }

    private companion object {
        const val NONE = KeyEvent.KEYCODE_UNKNOWN
    }
}
