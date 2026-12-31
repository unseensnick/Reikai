package reikai.presentation.components

import ca.mpreg.webgpuviewer.viewer.ImagePage
import ca.mpreg.webgpuviewer.viewer.ImageViewerState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PicturePageTest {
    @Test
    fun replacementAndDismissalReleaseOnlyTheOutgoingPage() {
        val state = ImageViewerState()
        val upright = ImagePage()
        val rotated = ImagePage()
        try {
            state.replacePicture(upright)
            state.replacePicture(rotated)

            assertTrue(upright.destroyed)
            assertFalse(rotated.destroyed)
            assertSame(rotated, state.fetchPage?.invoke(0))
            assertNull(state.fetchPage?.invoke(1))

            state.replacePicture(null)
            assertTrue(rotated.destroyed)
            assertNull(state.fetchPage)
        } finally {
            state.cleanup()
        }
    }
}
