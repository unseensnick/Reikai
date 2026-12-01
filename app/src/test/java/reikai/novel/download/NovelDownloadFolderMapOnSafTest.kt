package reikai.novel.download

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import eu.kanade.tachiyomi.data.download.DownloadProvider
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.storage.FakeSafProvider
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.storage.service.StorageManager
import kotlin.time.Instant

/**
 * The provider keeps the source folders it read. On a picked folder a deleted source folder's document makes nothing,
 * so a delete has to drop what was kept, or the next write to that source fails once.
 */
@RunWith(RobolectricTestRunner::class)
class NovelDownloadFolderMapOnSafTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun setUp() = FakeSafProvider.install(context, tmp.root)

    @Test
    fun `a novel written after its source's last one was deleted is written on the first try`() {
        val root = FakeSafProvider.picked(context, tmp.newFolder("Reikai", "novel_downloads"))
        val libraryPreferences = LibraryPreferences(InMemoryPreferenceStore())
        val provider = NovelDownloadProvider(
            context = context,
            storageManager = mockk<StorageManager> { every { getNovelDownloadsDirectory() } returns root },
            downloadProvider = DownloadProvider(mockk(), mockk(), libraryPreferences),
            libraryPreferences = libraryPreferences,
            novelPreferences = NovelPreferences(InMemoryPreferenceStore()),
        )
        val first = Novel.create().copy(id = 1L, source = "src", url = "/a", title = "First")
        provider.writeChapter(first, chapter, "<p>one</p>")
        provider.deleteNovel(first)

        provider.writeChapter(first.copy(id = 2L, url = "/b", title = "Second"), chapter, "<p>two</p>") shouldBe true
    }

    private val chapter = NovelChapter(
        id = 7L, novelId = 1L, url = "/c/1", name = "Chapter 1", read = false, bookmark = false,
        lastTextProgress = 0L, chapterNumber = 1.0, sourceOrder = 0L,
        dateFetch = Instant.fromEpochMilliseconds(0L), dateUpload = null, page = "",
    )
}
