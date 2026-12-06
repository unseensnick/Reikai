package reikai.presentation.reader.text

import io.kotest.matchers.shouldBe
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Read aloud speaks a bilingual pair's translation and leaves its original out, counting only what it speaks. */
@RunWith(RobolectricTestRunner::class)
class BilingualParagraphsTest {

    @Test
    fun `a bilingual original is not a paragraph read aloud counts`() {
        val html = "<p><span class=\"rk-original\">원문입니다.</span><br>" +
            "<span data-rk-src=\"0\" class=\"rk-translation\">Translated.</span></p><p>Next.</p>"

        chapterParagraphs(html, baseUrl = null) shouldBe listOf("Translated.", "Next.")
    }
}
