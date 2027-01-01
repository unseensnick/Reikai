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
import java.io.File
import kotlin.time.Instant

/**
 * The provider keeps the source folders it read. On a picked folder a deleted source folder's document makes nothing,
 * so a kept handle to one has to be read again.
 */
@RunWith(RobolectricTestRunner::class)
class NovelDownloadFolderMapOnSafTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    private lateinit var downloads: File
    private lateinit var provider: NovelDownloadProvider

    private val first = Novel.create().copy(id = 1L, source = "src", url = "/a", title = "First")

    @Before
    fun setUp() {
        FakeSafProvider.install(context, tmp.root)
        downloads = tmp.newFolder("Reikai", "novel_downloads")
        val root = FakeSafProvider.picked(context, downloads)
        val libraryPreferences = LibraryPreferences(InMemoryPreferenceStore())
        provider = NovelDownloadProvider(
            context = context,
            storageManager = mockk<StorageManager> { every { getNovelDownloadsDirectory() } returns root },
            downloadProvider = DownloadProvider(mockk(), mockk(), libraryPreferences),
            libraryPreferences = libraryPreferences,
            novelPreferences = NovelPreferences(InMemoryPreferenceStore()),
        )
    }

    /** Nothing here drops the map, so only the retry on a folder that makes nothing gets the write through. */
    @Test
    fun `a write to a source whose folder was deleted outside the app goes through on the first try`() {
        val _ = provider.writeChapter(first, chapter, "<p>one</p>")
        val _ = provider.findNovelDir(first) // the map now holds the source folder
        File(downloads, "src").deleteRecursively()

        provider.writeChapter(first.copy(id = 2L, url = "/b", title = "Second"), chapter, "<p>two</p>") shouldBe true
    }

    /** A delete that took the source folder forgets it, so the next lookup reads the root again (a trusted read). */
    @Test
    fun `deleting a source's last series reads the root again at the next lookup`() {
        val _ = provider.writeChapter(first, chapter, "<p>one</p>")
        provider.deleteNovel(first, provider.findNovelDir(first))
        var rootListings = 0
        FakeSafProvider.onCall =
            { call, target -> if (call == "queryChildDocuments" && target == downloads) rootListings++ }

        val _ = provider.findNovelDir(first)

        (rootListings > 0) shouldBe true
    }

    private val chapter = NovelChapter(
        id = 7L, novelId = 1L, url = "/c/1", name = "Chapter 1", read = false, bookmark = false,
        lastTextProgress = 0L, chapterNumber = 1.0, sourceOrder = 0L,
        dateFetch = Instant.fromEpochMilliseconds(0L), dateUpload = null, page = "",
    )
}
