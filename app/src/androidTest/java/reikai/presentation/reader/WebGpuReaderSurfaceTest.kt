package reikai.presentation.reader

import android.graphics.Color
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ca.mpreg.webgpuviewer.renderer.Image
import ca.mpreg.webgpuviewer.viewer.ImagePage
import ca.mpreg.webgpuviewer.viewer.ImageViewerContinuousState
import ca.mpreg.webgpuviewer.viewer.ImageViewerState
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer

@RunWith(AndroidJUnit4::class)
class WebGpuReaderSurfaceTest {

    @Test
    fun aStripAppliesAndRemovesInversion() = checkInversion(ImageViewerContinuousState())

    @Test
    fun aPagedViewerAppliesAndRemovesInversion() = checkInversion(ImageViewerState())

    private fun checkInversion(state: ImageViewerState) {
        val adjust = mutableStateOf(PageColorAdjust(inverted = true))
        val pixels = ByteBuffer.allocateDirect(WIDTH * HEIGHT * 4)
        repeat(WIDTH * HEIGHT) { pixels.putInt(0xff0000ff.toInt()) }
        pixels.rewind()
        val page = ImagePage.ImageSingle(runBlocking { Image(pixels, WIDTH, HEIGHT) })
        state.fetchPage = { index -> page.takeIf { index == 0 } }
        try {
            ActivityScenario.launch(WebViewHostActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        CompositionLocalProvider(LocalPageColorAdjust provides adjust.value) {
                            WebGpuReaderSurface(Modifier.fillMaxSize(), state)
                        }
                    }
                }
                awaitPixel("cyan") { Color.red(it) < 60 && Color.green(it) > 200 && Color.blue(it) > 200 }
                scenario.onActivity { adjust.value = PageColorAdjust() }
                awaitPixel("red") { Color.red(it) > 200 && Color.green(it) < 60 && Color.blue(it) < 60 }
            }
        } finally {
            state.fetchPage = null
            page.cleanup()
        }
    }

    private fun awaitPixel(expected: String, matches: (Int) -> Boolean) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val deadline = SystemClock.uptimeMillis() + 10_000
        var pixel: Int
        do {
            val shot = checkNotNull(automation.takeScreenshot())
            pixel = shot.getPixel(shot.width / 2, shot.height / 2)
            shot.recycle()
            if (matches(pixel)) return
            Thread.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Expected $expected in the middle of the page, saw ${pixel.toUInt().toString(16)}")
    }

    private companion object {
        const val WIDTH = 256
        const val HEIGHT = 768
    }
}
