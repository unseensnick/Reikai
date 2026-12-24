package reikai.novel.content

import io.kotest.matchers.shouldBe
import org.jsoup.Jsoup
import org.junit.jupiter.api.Test

/** Which lists of a chapter's page take their side from their own text. */
class NovelListDirectionTest {

    @Test
    fun `a list goes by its own text unless the markup around it names a direction`() {
        val page = NovelHtmlUtils.sanitizeForRender(
            """<ul><li>a<ol><li>b</li></ol></li></ul><ul dir="ltr"><li>c</li></ul><div dir="rtl"><ul><li>d</li></ul></div>""",
            RenderTarget.WEB_VIEW,
            keepEmbeddedCss = false,
            keepEmbeddedJs = false,
            blockMedia = false,
        )

        Jsoup.parseBodyFragment(page).select("ul, ol").map { it.attr("dir") } shouldBe listOf("auto", "", "ltr", "")
    }
}
