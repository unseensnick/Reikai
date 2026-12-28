package eu.kanade.tachiyomi.data.backup

import eu.kanade.domain.chapter.interactor.GetAvailableScanlators
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

/**
 * The manga restore's own chapter writes, run over real SQL. A chapter whose read state differs from the
 * backup's keeps the device's larger page count, which the shared length case in RestoreMergeConformanceTest
 * cannot reach: there every other field matches.
 */
class MangaRestoreChaptersTest {

    @Test
    fun `restoring missing groups preserves the filter without hiding a group literally named Unknown`() = runTest {
        MangaRestoreHarness.create().use { harness ->
            val id = harness.insert(Manga.create().copy(url = "u", source = 1L, title = "T"))
            val backup = BackupManga(
                source = 1L,
                url = "u",
                title = "T",
                excludedScanlators = listOf(""),
                chapters = listOf(
                    BackupChapter(url = "a", name = "A"),
                    BackupChapter(url = "b", name = "B", scanlator = "  "),
                    BackupChapter(url = "c", name = "C", scanlator = "Unknown"),
                ),
            )
            harness.restorer().restore(listOf(backup), emptyList())

            val available = GetAvailableScanlators(harness.chapters)
            available.await(id) shouldBe setOf("", "Unknown")
            available.subscribe(id).first() shouldBe setOf("", "Unknown")
            harness.chapters.getChapterByMangaId(id, applyScanlatorFilter = true).map { it.url } shouldBe listOf("c")
            harness.chapters.getChapterByMangaId(id, applyScanlatorFilter = false).size shouldBe 3
        }
    }

    /** Restores [backup] over the device's [device] chapter and returns the page count stored after. */
    private suspend fun restoredPageCount(backup: BackupChapter, device: Chapter): Int =
        MangaRestoreHarness.create().use { harness ->
            val mangaId = harness.insert(Manga.create().copy(url = "u", source = 1L, title = "T"))
            harness.insert(device.copy(mangaId = mangaId))

            harness.restorer().restore(
                listOf(BackupManga(source = 1L, url = "u", title = "T", chapters = listOf(backup))),
                emptyList(),
            )
            harness.chapters.getChapterByMangaId(mangaId).single().pageCount
        }

    @Test
    fun `a page count already on the device survives a backup that predates the column`() = runTest {
        val backup = BackupChapter(url = "c1", name = "C1", read = false, lastPageRead = 0)
        val device = Chapter.create().copy(url = "c1", name = "C1", read = false, lastPageRead = 30, pageCount = 38)

        restoredPageCount(backup, device) shouldBe 38
    }

    @Test
    fun `a restored chapter's name is found by the chapter search in another case`() = runTest {
        MangaRestoreHarness.create().use { harness ->
            val mangaId = harness.insert(Manga.create().copy(url = "u", source = 1L, title = "T"))
            val backup = BackupChapter(url = "c1", name = "Глава 1")

            harness.restorer().restore(
                listOf(BackupManga(source = 1L, url = "u", title = "T", chapters = listOf(backup))),
                emptyList(),
            )

            harness.chapters.getMangaIdsWithChapterNameLike("глава") shouldBe setOf(mangaId)
        }
    }
}
