package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupNovelChapter
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.novel.model.Novel
import reikai.domain.reader.ChapterProgress

/**
 * A backup carries a chapter's page and page count as int64, and a file is the one place either
 * arrives from outside the app. A plain narrow to Int wraps an oversized value to a negative index,
 * so the restore clamps it into range instead. A novel chapter's progress is clamped to a chapter's length.
 */
class BackupChapterPageClampTest {

    private fun restored(lastPageRead: Long = 0, pageCount: Long = 0) =
        BackupChapter(url = "c", name = "C", lastPageRead = lastPageRead, pageCount = pageCount).toChapterImpl()

    // Past the Int range it restores as the highest page rather than a negative one.
    @ParameterizedTest
    @CsvSource("2147483648, 2147483647", "-5, 0")
    fun `a page outside the Int range restores clamped into it`(page: Long, expected: Int) {
        restored(lastPageRead = page).lastPageRead shouldBe expected
    }

    @Test
    fun `a page count past the Int range restores as the highest count rather than a negative one`() {
        restored(pageCount = Int.MAX_VALUE + 1L).pageCount shouldBe Int.MAX_VALUE
    }

    // A novel chapter's place is hundredths of a percent, so the same holds within 0 to 100%.
    private fun restoredNovel(progress: Long) =
        BackupNovelChapter(
            url = "c",
            name = "C",
            lastTextProgress = progress,
        ).toChapterImpl(novelId = 1L).lastTextProgress

    @ParameterizedTest
    @CsvSource("500000, $FULL", "-5, 0")
    fun `a novel chapter's progress outside 0 to 100 percent restores clamped into it`(progress: Long, expected: Long) {
        restoredNovel(progress) shouldBe expected
    }

    // The details page lists every page, so an oversized count would build that many keys on every open.
    @Test
    fun `a novel page count past the listable maximum restores as the maximum`() {
        BackupNovel(source = "s", url = "u", totalPages = 2_000_000_000L).toNovelImpl().totalPages shouldBe
            Novel.MAX_PAGES
    }

    private companion object {
        const val FULL = ChapterProgress.Percent.FULL
    }
}
