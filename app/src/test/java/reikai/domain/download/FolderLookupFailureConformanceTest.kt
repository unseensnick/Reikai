package reikai.domain.download

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadProvider
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.ParameterizedRobolectricTestRunner.Parameters
import reikai.domain.novel.LnSourceIdentity
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.novel.download.NovelDownloadProvider
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.storage.FakeSafProvider
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import kotlin.time.Instant

/**
 * The device's picked-folder provider answers a failed lookup of one folder as absent, and a folder made over it
 * lands beside the real one as "Title (1)". Both download engines find their source and series folders by a listing
 * instead, so a download goes where the earlier ones are or fails, and never makes a second folder.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class FolderLookupFailureConformanceTest(private val half: Half, private val failing: Level) {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var downloads: File

    @Before
    fun setUp() {
        FakeSafProvider.install(context, tmp.root)
        downloads = tmp.newFolder("Reikai", "downloads")
    }

    @Test
    fun `a folder whose own lookup fails is never made a second time`() = runTest {
        val sourceFolder = File(downloads, half.sourceFolder)
        File(sourceFolder, "Title").mkdirs()
        FakeSafProvider.failingDocuments += if (failing == Level.SOURCE) sourceFolder else File(sourceFolder, "Title")

        val _ = runCatching { half.makeSeriesFolder(context, FakeSafProvider.picked(context, downloads)) }

        (downloads.list()!!.toList() to sourceFolder.list()!!.toList()) shouldBe
            (listOf(half.sourceFolder) to listOf("Title"))
    }

    enum class Level { SOURCE, SERIES }

    companion object {
        @JvmStatic
        @Parameters(name = "{0}, {1}")
        fun cases() = listOf(MangaHalf(), NovelHalf()).flatMap { half -> Level.entries.map { arrayOf(half, it) } }
    }

    /** One engine finding or making `<sourceFolder>/Title` under the picked downloads root. */
    interface Half {
        val sourceFolder: String
        suspend fun makeSeriesFolder(context: Context, downloads: UniFile)
    }

    class MangaHalf : Half {
        override fun toString() = "manga"
        override val sourceFolder = "src (EN)"

        override suspend fun makeSeriesFolder(context: Context, downloads: UniFile) {
            val storage = mockk<StorageManager> { every { getDownloadsDirectory() } returns downloads }
            val _ = DownloadProvider(context, storage, LibraryPreferences(InMemoryPreferenceStore()))
                .getMangaDir("Title", StubSource(id = 1L, lang = "en", name = "src"))
                .getOrThrow()
        }
    }

    class NovelHalf : Half {
        override fun toString() = "novel"

        // The bare id 0.5.1 named it by, so a lookup by the new name `tachiyomi_1 [src EN]` alone would miss it
        override val sourceFolder = "tachiyomi_1"

        override suspend fun makeSeriesFolder(context: Context, downloads: UniFile) {
            val libraryPreferences = LibraryPreferences(InMemoryPreferenceStore())
            val provider = NovelDownloadProvider(
                context = context,
                storageManager = mockk<StorageManager> { every { getNovelDownloadsDirectory() } returns downloads },
                downloadProvider = DownloadProvider(mockk(), mockk(), libraryPreferences),
                libraryPreferences = libraryPreferences,
                novelPreferences = NovelPreferences(EmittingPreferenceStore()).apply {
                    seenNovelSources().set(mapOf("tachiyomi:1" to LnSourceIdentity(name = "src", lang = "en")))
                },
            )
            val novel = Novel.create().copy(id = 1L, source = "tachiyomi:1", url = "/n", title = "Title")
            val _ = provider.writeChapter(novel, chapter, "<p>text</p>")
        }

        private val chapter = NovelChapter(
            id = 7L, novelId = 1L, url = "/c/1", name = "Chapter 1", read = false, bookmark = false,
            lastTextProgress = 0L, chapterNumber = 1.0, sourceOrder = 0L,
            dateFetch = Instant.fromEpochMilliseconds(0L), dateUpload = null, page = "",
        )
    }
}
