package reikai.presentation.reader.web

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import reikai.domain.novel.NovelTextAlign
import reikai.presentation.reader.NovelReaderSettings

class NovelWebTextAlignTest {

    // The page's own "left" would hold an Arabic paragraph against the left, where the text renderer starts it at the right
    @Test
    fun `left on the page is where a paragraph starts, as the text renderer lays it out`() {
        NovelTextAlign.entries.associateWith(::cssOf) shouldBe mapOf(
            NovelTextAlign.LEFT to "start",
            NovelTextAlign.CENTER to "center",
            NovelTextAlign.JUSTIFY to "justify",
            NovelTextAlign.RIGHT to "right",
        )
    }

    private fun cssOf(align: NovelTextAlign): String {
        val settings = mockk<NovelReaderSettings>(relaxed = true) { every { textAlign } returns align }
        return Regex("--rk-text-align:([^;]*);").find(NovelWebDocument.variables(settings, 0))!!.groupValues[1]
    }
}
