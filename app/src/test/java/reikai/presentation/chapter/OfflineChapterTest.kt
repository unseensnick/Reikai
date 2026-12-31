package reikai.presentation.chapter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class OfflineChapterTest {
    @Test
    fun `pages use natural order and leave metadata out`() {
        val pages = offlinePageNames(listOf("10.webp", "ComicInfo.xml", "2.jpg", "3.PNG", ".nomedia"))

        assertEquals(listOf("2.jpg", "3.PNG", "10.webp"), pages)
    }

    @Test
    fun `ambiguous archive entries cannot silently select a different page`() {
        assertTrue(runCatching { offlinePageNames(listOf("1.jpg", "1.jpg")) }.isFailure)
    }

    @Test
    fun `only inline images survive and link targets never become reader commands`() {
        val blocks = offlineNovelBlocks(
            """<script>alert('x')</script><a href="https://example.invalid/">Story</a>
            <img src="data:image/png;base64,AQID"><img src="https://example.invalid/page.png">
            <img src="file:///outside"><p>End</p>""",
        )
        val paragraphs = blocks.filterIsInstance<OfflineBlock.Paragraph>()
        val pictures = blocks.filterIsInstance<OfflineBlock.Picture>()

        assertEquals(listOf("Story", "End"), paragraphs.map { it.text.trim() })
        assertEquals("AQID", pictures.first().data)
        assertEquals(3, pictures.size)
        assertNull(pictures[1].data)
        assertNull(pictures[2].data)
    }
}
