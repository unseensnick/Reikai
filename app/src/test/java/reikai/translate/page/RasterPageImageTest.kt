package reikai.translate.page

import android.graphics.BitmapFactory
import android.graphics.Color
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.shouldBe
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import kotlin.math.roundToInt

/** A numbered page as an engine is sent it: its label beside the box, the size of the image sent at any scale. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RasterPageImageTest(private val width: Int, private val height: Int, private val scale: Float) {

    @Test
    fun `a block's number sits beside its box, the same size in the image sent however far the page is scaled`() {
        val box = Box(width / 2, height / 3, width * 3 / 4, height * 2 / 3)
        val page = Raster(width, height, IntArray(width * height) { Color.WHITE })

        val sent = RasterPageImage(page).numbered(listOf(box), maxSide = 2100, maxPixels = 3_000_000)
        val image = BitmapFactory.decodeByteArray(sent.jpeg, 0, sent.jpeg.size)
        fun red(x: Int, y: Int) = image.getPixel(x, y).let { Color.red(it) > 180 && Color.green(it) < 90 }
        // Just left of the outline, in the label's own padding, where no digit is drawn
        val labelX = (box.left * scale).roundToInt() - 5
        val labelRows = (0 until image.height).count { red(labelX, it) }
        val centre = image.getPixel(
            ((box.left + box.right) / 2 * scale).toInt(),
            ((box.top + box.bottom) / 2 * scale).toInt(),
        )

        image.width shouldBe (width * scale).roundToInt()
        labelRows shouldBeInRange 20..36
        Color.green(centre) shouldBeGreaterThan 240
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} x {1}, sent at {2}")
        fun pages() = listOf(arrayOf<Any>(400, 300, 1f), arrayOf<Any>(4000, 3000, 0.5f))
    }
}
