package reikai.presentation.reader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import ca.mpreg.webgpuviewer.viewer.ImageViewer
import ca.mpreg.webgpuviewer.viewer.ImageViewerContinuous
import ca.mpreg.webgpuviewer.viewer.ImageViewerContinuousState
import ca.mpreg.webgpuviewer.viewer.ImageViewerState

@Composable
internal fun WebGpuReaderSurface(modifier: Modifier, state: ImageViewerState) {
    // The page table leaves reader chrome untouched and keeps mipmaps enabled in both modes.
    val adjust = LocalPageColorAdjust.current
    val lut = remember(adjust) { adjust.lut() }
    SideEffect { state.imageLut = lut }
    if (state is ImageViewerContinuousState) {
        ImageViewerContinuous(modifier = modifier, state = state)
    } else {
        ImageViewer(modifier = modifier, state = state)
    }
}
