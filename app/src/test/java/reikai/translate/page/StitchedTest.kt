package reikai.translate.page

import android.graphics.Bitmap
import android.graphics.Color
import io.kotest.matchers.shouldBe
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** A strip's lettered tiles drawn back into its page, each at its own rows. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StitchedTest {

    private fun tile(rows: Int, colour: Int) =
        Bitmap.createBitmap(4, rows, Bitmap.Config.ARGB_8888).apply { eraseColor(colour) }

    @Test
    fun `each tile lands on its own rows of the page, and is recycled`() {
        val top = tile(3, Color.RED)
        val bottom = tile(4, Color.BLUE)

        val page = stitched(listOf(top, bottom), listOf(0..2, 3..6))

        page.height shouldBe 7
        (0 until 7).map { page.getPixel(1, it) } shouldBe List(3) { Color.RED } + List(4) { Color.BLUE }
        listOf(top.isRecycled, bottom.isRecycled) shouldBe listOf(true, true)
    }

    @Test
    fun `a page of one tile is that tile, not a copy`() {
        val only = tile(5, Color.GREEN)

        stitched(listOf(only), listOf(0..4)) shouldBe only
    }
}
