package reikai.presentation.reader.text

import android.content.Context
import android.text.Layout
import android.view.View.MeasureSpec
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.test.core.app.ApplicationProvider
import eu.kanade.tachiyomi.R
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import reikai.domain.novel.NovelTextAlign
import reikai.presentation.reader.NovelReaderSettings
import kotlin.math.abs

/** The app theme lays every text view out in the app language's direction; a chapter goes by its own text. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NovelTextDirectionTest {

    @Test
    fun `each paragraph runs in the direction of its own first letter`() {
        val layout = laidOut(NovelTextAlign.LEFT)

        (0 until layout.lineCount).map { layout.getParagraphDirection(it) } shouldBe listOf(
            Layout.DIR_RIGHT_TO_LEFT,
            Layout.DIR_LEFT_TO_RIGHT,
            Layout.DIR_RIGHT_TO_LEFT,
            Layout.DIR_LEFT_TO_RIGHT,
        )
    }

    @Test
    fun `each alignment puts Arabic and English paragraphs on the side it names`() {
        NovelTextAlign.entries.associateWith { align ->
            val layout = laidOut(align)
            (0 until layout.lineCount).map { layout.sideOf(it) }
        } shouldBe mapOf(
            // The default side is where the paragraph starts
            NovelTextAlign.LEFT to listOf(Side.RIGHT, Side.LEFT, Side.RIGHT, Side.LEFT),
            NovelTextAlign.CENTER to List(4) { Side.CENTER },
            NovelTextAlign.JUSTIFY to listOf(Side.RIGHT, Side.LEFT, Side.RIGHT, Side.LEFT),
            NovelTextAlign.RIGHT to List(4) { Side.RIGHT },
        )
    }

    private enum class Side { LEFT, CENTER, RIGHT }

    private fun Layout.sideOf(line: Int): Side {
        val before = getLineLeft(line)
        val after = width - getLineRight(line)
        return if (abs(before - after) < 2f) {
            Side.CENTER
        } else if (before < after) {
            Side.LEFT
        } else {
            Side.RIGHT
        }
    }

    // Arabic, English, Arabic holding an English name, and English holding an Arabic one
    private fun laidOut(align: NovelTextAlign): Layout {
        val context = ContextThemeWrapper(ApplicationProvider.getApplicationContext<Context>(), R.style.Theme_Tachiyomi)
        val settings = mockk<NovelReaderSettings>(relaxed = true) {
            every { fontSize } returns 16
            every { lineHeight } returns 1.5f
            every { fontFamily } returns ""
            every { textAlign } returns align
        }
        val view = TextView(context)
        NovelTextStyle.apply(view, settings, context, mockk(relaxed = true))
        view.text = "مات الكابتن!\nThe captain is dead!\nقال Yun Che نعم.\nHe said نعم to him."
        view.measure(MeasureSpec.makeMeasureSpec(2000, MeasureSpec.EXACTLY), MeasureSpec.UNSPECIFIED)
        return view.layout
    }
}
