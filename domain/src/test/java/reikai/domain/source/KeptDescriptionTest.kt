package reikai.domain.source

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import reikai.domain.entry.SourceDetails
import tachiyomi.domain.manga.model.ExtraInfo

class KeptDescriptionTest {

    private val details = SourceDetails(extraInfo = listOf(ExtraInfo("Pages", "120 pages")))

    @Test
    fun `a stored description that only repeats what the source now tells apart is cleared`() {
        keptDescription("Pages: 120 pages", null, details) shouldBe ""
    }

    @Test
    fun `a real description stays when the source sends none this time`() {
        keptDescription("A story", null, details) shouldBe "A story"
        keptDescription("Pages: 120 pages", null, SourceDetails.NONE) shouldBe "Pages: 120 pages"
    }

    @Test
    fun `the text the source sends always wins`() {
        keptDescription("Pages: 120 pages", "New", details) shouldBe "New"
    }
}
