package reikai.presentation.reader

import android.graphics.Bitmap
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.util.system.ImageUtil
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class ReaderImageFailureTest {
    @Test
    fun selectingAnInvalidPageBeforeItLoadsReportsOneError() {
        val errors = AtomicInteger()
        val error = CountDownLatch(1)
        ActivityScenario.launch(WebViewHostActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val view = ReaderPageImageView(activity)
                activity.setContentView(view)
                view.onImageLoadError = {
                    errors.incrementAndGet()
                    error.countDown()
                }
                view.setImage(Buffer().writeUtf8("invalid image"), false, ReaderPageImageView.Config(0))
                view.onPageSelected(true)
            }
            assertTrue(error.await(10, TimeUnit.SECONDS))
            assertEquals(1, errors.get())
        }
    }

    @Test
    fun pngProbeDoesNotReadTheWholeStream() {
        val out = ByteArrayOutputStream()
        Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, out)
        val stream = (out.toByteArray() + ByteArray(2 shl 20)).inputStream()
        assertEquals(ImageUtil.ImageType.PNG, ImageUtil.findImageType(stream))
        assertTrue(stream.available() > 1 shl 20)
    }
}
