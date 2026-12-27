package reikai.presentation.reader

import eu.kanade.tachiyomi.ui.reader.model.ChapterTransition
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter

class WebGpuReaderFailureTest {
    @Test
    fun `a detached or lost surface waits for recreation while a device failure switches readers`() {
        GpuAvailability.shouldFallBack("no render surface") shouldBe false
        GpuAvailability.shouldFallBack("render surface lost") shouldBe false
        GpuAvailability.shouldFallBack("render retries exhausted") shouldBe true
        GpuAvailability.shouldFallBack("device lost") shouldBe true
    }

    @Test
    fun `chapter and transition diagnostics use local ids`() {
        val chapter = Chapter.create().copy(id = 42L, name = "Private", url = "https://example.org/private")
        val from = ReaderChapter(chapter)
        val to = ReaderChapter(chapter.copy(id = 43L))
        ChapterTransition.Next(from, to).toString() shouldBe "Next(from=42, to=43)"
        ChapterTransition.Prev(from, null).toString() shouldBe "Prev(from=42, to=null)"
        from.toString() shouldBe "ReaderChapter(id=42)"
    }
}
