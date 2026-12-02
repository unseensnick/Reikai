package reikai.presentation.reader

import kotlinx.coroutines.flow.Flow
import tachiyomi.core.common.preference.Preference

/**
 * How a viewport moves on its own, in one of two shapes, each with the setting its rate is read from.
 * The engine owns whether it runs and when it pauses; the viewport only says how to take a step or how
 * to move at a speed, and the settings sheet offers whichever rate the shape running now reads.
 */
sealed interface ViewportAutoScroll {

    /**
     * Turns a page every [intervalSeconds], counted from when the page on screen is [ShownPage.ready],
     * so a loading page does not use up its reading time. Only this shape is asked about readiness,
     * since a continuous scroll holds itself at a page that is still loading.
     */
    class Stepped(
        val intervalSeconds: Preference<Int>,
        val shownPage: Flow<ShownPage>,
        val advance: () -> Unit,
    ) : ViewportAutoScroll

    /**
     * Scrolls at [speed], in CSS pixels a frame at 60Hz, while [run] is given it; 0 stops, and a negative
     * speed scrolls back, which a held key asks for. Called with 0 after the viewport may already be
     * destroyed, so that call must be safe then. [heldKeySpeed] is a held key's rate in the same unit.
     */
    class Continuous(
        val speed: Preference<Float>,
        val heldKeySpeed: () -> Float,
        val run: (Float) -> Unit,
    ) : ViewportAutoScroll
}

/** The page a stepped scroll is counting on. [key] changes when a different page, or a reload, shows. */
data class ShownPage(val key: Any, val ready: Boolean)

/**
 * A held key's scrolling rate for a viewport [heightPx] tall at [density]: a screen every five seconds, in
 * [ViewportAutoScroll.Continuous]'s unit. Every scrolling viewport of both content types reads it.
 */
fun heldKeySpeed(heightPx: Int, density: Float): Float =
    heightPx / density / HELD_KEY_SECONDS_A_SCREEN / FrameScroller.FRAMES_PER_SECOND

private const val HELD_KEY_SECONDS_A_SCREEN = 5f
