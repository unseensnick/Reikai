package reikai.presentation.reader.text

import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import io.kotest.matchers.collections.shouldBeEmpty
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

/** The native renderer draws a chapter in the theme's colours, as WebView mode's overrides do by default. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class ChapterSourceColoursTest(private val name: String, private val html: String) {

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun fixtures() = listOf(
            arrayOf("inline text colour", "<p>Plain <span style=\"color:#111111\">dark</span> text</p>"),
            arrayOf("paragraph colour", "<p style=\"color: #141414\">Dark paragraph</p>"),
            arrayOf("font colour", "<p>Plain <font color=\"#000000\">black</font> text</p>"),
            arrayOf("background colour", "<p><span style=\"background-color:#ffffff\">boxed</span></p>"),
        )
    }

    @Test
    fun `a chapter's own colours do not reach the screen`() {
        val text = chapterSpanned(html, "https://example.org/novel/1", displayWidth = 1080, imageGetter = null)

        (
            text.getSpans(0, text.length, ForegroundColorSpan::class.java).toList() +
                text.getSpans(0, text.length, BackgroundColorSpan::class.java)
            ).shouldBeEmpty()
    }
}
