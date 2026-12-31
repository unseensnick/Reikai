package reikai.domain.chapter

import eu.kanade.tachiyomi.source.model.SChapter
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.service.ChapterRecognition

/** The number a source sends through API 1.7, as the older field the app reads carries it. */
class UnnumberedChapterTest {

    private fun number(sent: SChapter.() -> Unit): Double {
        val chapter = SChapter.create().apply(sent)
        return ChapterRecognition.parseChapterNumber("Title", "Post #12345", chapter.chapter_number.toDouble())
    }

    @Test
    fun `a chapter its source calls unnumbered is not numbered from its name`() {
        number { number = null } shouldBe -2.0
        number { chapter_number = -2f } shouldBe -2.0
    }

    @Test
    fun `a chapter its source says nothing of is`() {
        number { } shouldBe 12345.0
        number { chapter_number = -1f } shouldBe 12345.0
    }
}
