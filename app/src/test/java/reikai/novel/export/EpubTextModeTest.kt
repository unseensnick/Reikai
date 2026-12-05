package reikai.novel.export

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** How a book of each original with its translation lays them out. */
class EpubTextModeTest {

    @Test
    fun `each translation follows its original in the same block, marked as the translation`() {
        val translated = """<p><span data-rk-src="0">He ran.</span></p><p>Untouched</p>"""

        EpubTextMode.both(translated, listOf("그는 <b>뛰었다</b>.")) shouldBe
            "<p>그는 <b>뛰었다</b>.<br><span data-rk-src=\"0\" class=\"rk-translation\">He ran.</span></p>" +
            "<p>Untouched</p>"
    }
}
