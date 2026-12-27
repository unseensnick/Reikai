package reikai.domain.novel

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import kotlin.time.Instant

class NovelHiddenChaptersTest {

    private fun chapter(novelId: Long) = NovelChapter(
        id = 1L, novelId = novelId, url = "/c1", name = "c1", read = false, bookmark = false,
        lastTextProgress = 0L, chapterNumber = 1.0, sourceOrder = 0L,
        dateFetch = Instant.fromEpochMilliseconds(
            0L,
        ),
        dateUpload = null, page = "",
    )

    @Test
    fun `a chapter is keyed by the source of the novel that owns it`() {
        chapter(novelId = 2L).hiddenKey(Novel.create().copy(id = 2L, source = "sibling")) shouldBe "sibling|/c1"
    }
}
