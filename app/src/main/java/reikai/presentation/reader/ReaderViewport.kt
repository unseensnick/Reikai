package reikai.presentation.reader

import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import reikai.domain.reader.ChapterProgress

/**
 * What the host may ask of whatever renders the entry, with no manga type in any signature. Mihon's
 * `Viewer` is an adapter under this rather than the interface a novel viewer implements, because
 * `ViewerChapters` cannot carry a novel chapter without treating novels as manga.
 *
 * Chapter delivery is absent for that same reason: manga's arrives through `Viewer.setChapters` on
 * the unwrapped [MangaViewport], and a novel's through [ChapterWindow] on [TextViewport].
 */
interface ReaderViewport {

    /** Draws the reader into the host's page area. */
    @Composable
    fun Content(modifier: Modifier)

    /**
     * Right to left. The only shape question the host itself asks, to point the chapter navigator,
     * and neutral because every content type has a reading direction. Which viewer implementation is
     * running is a different question, and it belongs to whichever adapter owns those viewers.
     */
    val isRtl: Boolean

    /**
     * Moves the reader to [progress] inside the chapter it is showing. Typed rather than an `Int`, so
     * each adapter reads the unit its own medium produced and a scrub can never be interpreted as a
     * page count in one reader and a percentage in the other.
     */
    fun seekTo(progress: ChapterProgress)

    /**
     * The session has stepped to another chapter. A viewer that keeps one long view of many chapters
     * needs telling where the new one starts; a viewer that re-renders per chapter already knows.
     * Called only after a step that moved, so a failed step leaves the page where it was.
     */
    fun onChapterStepped()

    /**
     * The user picked a chapter out of the list and the session now holds it. Unlike a step, which
     * upstream lands at the first page, a pick resumes where that chapter was left. The default does
     * nothing, because a viewer that re-renders per chapter has already placed itself by the time this
     * is called.
     */
    fun onChapterOpened() = Unit

    /** How this viewport moves while auto-scroll runs. */
    val autoScroll: ViewportAutoScroll

    fun destroy()

    fun handleKeyEvent(event: KeyEvent): Boolean

    /**
     * Which way [event]'s key reads here, by [readerKeyDirection]: 1 on, -1 back, 0 for none. The engine
     * asks it to scroll a held key on through a [ViewportAutoScroll.Continuous] viewport.
     */
    fun keyDirection(event: KeyEvent): Int

    fun handleGenericMotionEvent(event: MotionEvent): Boolean
}
