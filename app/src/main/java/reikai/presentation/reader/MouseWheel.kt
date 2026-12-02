package reikai.presentation.reader

import android.view.InputDevice
import android.view.MotionEvent

/**
 * Whether a mouse wheel's [event] turns forward, null for any other event. Paged novels read it, where a wheel has
 * no column to scroll. Twin of `mouseWheelInput` in a viewer that turns pages, pinned by MouseWheelConformanceTest.
 */
fun wheelForward(event: MotionEvent): Boolean? {
    if (event.source and InputDevice.SOURCE_CLASS_POINTER == 0 || event.action != MotionEvent.ACTION_SCROLL) return null
    val scroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
    return if (scroll == 0f) null else scroll < 0f
}

/**
 * Whether a novel's wheel [event] turns the page forward, null where it turns none: a scrolling novel scrolls its
 * own column, and one under the opening veil takes no input. Both renderers ask this.
 */
fun novelWheelTurn(event: MotionEvent, paged: Boolean, veiled: Boolean): Boolean? =
    if (!paged || veiled) null else wheelForward(event)

/**
 * Whether a novel's wheel [event] scrolls its own column, which is the reader moving the page, as a drag is: no
 * finger touches, so nothing else says so. A paged novel turns instead ([novelWheelTurn]). Both renderers ask this.
 */
fun novelWheelScrolls(event: MotionEvent, paged: Boolean, veiled: Boolean): Boolean =
    !paged && !veiled && wheelForward(event) != null
