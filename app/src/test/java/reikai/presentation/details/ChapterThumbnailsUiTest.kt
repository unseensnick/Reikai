package reikai.presentation.details

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import reikai.domain.entry.ChapterDetails
import tachiyomi.domain.chapter.model.ChapterThumbnail

class ChapterThumbnailsUiTest {

    private fun ratio(vararg ratios: Double?) = ChapterThumbnailsUi.of(
        cover = "cover",
        chapters = ratios.map { ratio -> ChapterDetails(thumbnail = ratio?.let { ChapterThumbnail.of("/t.jpg", it) }) },
    ).ratio

    @Test
    fun `every row takes the shape in the middle of the list's, within bounds`() {
        ratio(1.5, null, 1.4, 9.0) shouldBe 1.5f
        ratio(9.0) shouldBe 2f
        ratio(null) shouldBe 1f
    }
}
