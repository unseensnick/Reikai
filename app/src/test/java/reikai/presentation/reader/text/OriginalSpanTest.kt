package reikai.presentation.reader.text

import io.kotest.matchers.shouldBe
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The native renderer keeps which original each translated stretch came from, for a long press to show. */
@RunWith(RobolectricTestRunner::class)
class OriginalSpanTest {

    @Test
    fun `a translated stretch keeps its original's index over its own text`() {
        val text = chapterSpanned(
            "<p>Before <span data-rk-src=\"3\">He ran.</span></p>",
            null,
            displayWidth = 1080,
            imageGetter = null,
        )

        text.getSpans(0, text.length, OriginalSpan::class.java).map {
            it.index to text.substring(text.getSpanStart(it), text.getSpanEnd(it))
        } shouldBe listOf(3 to "He ran.")
    }
}
