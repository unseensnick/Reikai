package reikai.domain.download

import eu.kanade.tachiyomi.data.download.DownloadManager
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager

/**
 * The reader's delete-after-read waits in the pending list until the reader closes, and reading the list
 * clears it, so a chapter skipped then is never deleted. What goes is judged by the row as stored by then.
 * Manga's half; DeleteNovelChaptersBehindReaderTest holds the novel reader's.
 */
class PendingDeleteTest {

    private val manga = Manga.create().copy(id = 1L, source = 5L)
    private val pending = Chapter.create().copy(id = 10L, mangaId = manga.id)

    /** What closing the reader deletes, with [stored] the pending chapter's row by then. */
    private suspend fun deleted(stored: Chapter?, excludedCategories: Set<String> = emptySet()): List<Long> {
        val deleted = mutableListOf<Long>()
        val store = InMemoryPreferenceStore(
            sequenceOf(InMemoryPreference("remove_exclude_categories", excludedCategories, emptySet<String>())),
        )
        val manager = spyk(
            DownloadManager(
                fileGuard = reikai.domain.download.openDownloadGuard(),
                context = mockk(relaxed = true),
                provider = mockk(),
                cache = mockk(),
                getCategories = mockk {
                    coEvery { await(manga.id) } returns listOf(Category(id = 3L, name = "c", order = 0L, flags = 0L))
                },
                sourceManager = mockk<SourceManager> {
                    coEvery { get(manga.source) } returns null
                    coEvery { getOrStub(manga.source) } returns mockk()
                },
                downloadPreferences = DownloadPreferences(store),
                getManga = mockk(),
                getChapter = mockk { coEvery { await(pending.id) } returns stored },
                downloader = mockk(),
                pendingDeleter = mockk { every { getPendingChapters() } returns mapOf(manga to listOf(pending)) },
                sourceTitles = mockk(),
                getChaptersByMangaId = mockk(),
            ),
        ).also { spy ->
            coEvery { spy.deleteChapters(any(), any(), any()) } answers {
                deleted += firstArg<List<Chapter>>().map { it.id }
            }
        }

        manager.deletePendingChapters()

        return deleted
    }

    @Test
    fun `a pending chapter of an uninstalled extension is deleted`() = runTest {
        deleted(pending.copy(read = true)) shouldBe listOf(10L)
    }

    @Test
    fun `a changed address cannot inherit a queued deletion`() = runTest {
        deleted(pending.copy(read = true, url = "/replacement")) shouldBe emptyList()
    }

    @Test
    fun `a chapter bookmarked after it was finished is kept`() = runTest {
        deleted(pending.copy(read = true, bookmark = true)) shouldBe emptyList()
    }

    @Test
    fun `a chapter whose read mark was never saved is kept`() = runTest {
        deleted(pending.copy(read = false)) shouldBe emptyList()
    }

    @Test
    fun `a chapter in a category kept from removal is kept`() = runTest {
        deleted(pending.copy(read = true), excludedCategories = setOf("3")) shouldBe emptyList()
    }
}
