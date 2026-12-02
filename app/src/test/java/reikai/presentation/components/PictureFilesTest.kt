package reikai.presentation.components

import android.graphics.Bitmap
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import eu.kanade.tachiyomi.data.saver.Image
import eu.kanade.tachiyomi.data.saver.ImageSaver
import eu.kanade.tachiyomi.data.saver.Location
import eu.kanade.tachiyomi.util.storage.cacheImageDir
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** What Save and Share in the picture viewer write, for a cover and a chapter's picture alike. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PictureFilesTest {

    private val context = ApplicationProvider.getApplicationContext<android.app.Application>()

    // A bitmap as the coil model, since Robolectric cannot decode an image file on every desktop.
    @Test
    fun `a picture with transparency is saved as a PNG`() = runTest {
        val picture = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply { setHasAlpha(true) }
        val saved = slot<Image>()
        val imageSaver = mockk<ImageSaver> { every { save(capture(saved)) } returns Uri.EMPTY }

        val _ = savePicture(context, imageSaver, picture, "Clear", folder = "", forSharing = false)

        saved.captured.data().use { it.readNBytes(2).toList() } shouldBe listOf(0x89.toByte(), 'P'.code.toByte())
    }

    /** Save pages into separate folders puts both readers' pictures in the series' own folder. */
    @Test
    fun `a picture saved into a series folder lands there`() = runTest {
        val saved = slot<Image>()
        val imageSaver = mockk<ImageSaver> { every { save(capture(saved)) } returns Uri.EMPTY }

        val _ =
            savePicture(context, imageSaver, Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888), "Page", "Saga", false)

        saved.captured.location shouldBe Location.Pictures.create("Saga")
    }

    /** Share hands the app a cache copy, so nothing lands in the user's Pictures folder. */
    @Test
    fun `a picture written to share goes to the cache, not Pictures`() = runTest {
        val saved = slot<Image>()
        val imageSaver = mockk<ImageSaver> { every { save(capture(saved)) } returns Uri.EMPTY }

        val _ =
            savePicture(context, imageSaver, Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888), "Page", "Saga", true)

        saved.captured.location shouldBe Location.Cache
    }

    @Test
    fun `a picture written to share replaces the one shared before`() = runTest {
        val earlier = context.cacheImageDir.apply { mkdirs() }.resolve("earlier.png").apply { writeText("x") }
        val imageSaver = mockk<ImageSaver> { every { save(any()) } returns Uri.EMPTY }

        val _ =
            savePicture(context, imageSaver, Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888), "Page", "Saga", true)

        earlier.exists() shouldBe false
    }

    @Test
    fun `a series folder is the series' title only with separate folders on`() {
        savedPictureFolder("Saga", perSeries = true) shouldBe "Saga"
        savedPictureFolder("Saga", perSeries = false) shouldBe ""
    }
}
