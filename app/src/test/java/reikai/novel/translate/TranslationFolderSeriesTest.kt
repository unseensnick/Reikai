package reikai.novel.translate

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadProvider
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import reikai.domain.entry.EntryId
import reikai.domain.novel.NovelPreferences
import reikai.novel.download.NovelDownloadProvider
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

/** Translations on a real disk, where a novel and a manga can share a source id string and a title. */
class TranslationFolderSeriesTest {

    @TempDir
    lateinit var root: File

    @BeforeEach
    fun stubStatics() = stubUniFileStatics()

    @AfterEach
    fun restoreStatics() = unstubUniFileStatics()

    private val folder by lazy {
        val libraryPreferences = LibraryPreferences(EmittingPreferenceStore())
        val storage = mockk<StorageManager> {
            every { getTranslationsDirectory() } returns UniFile.fromFile(root)
            every { getNovelDownloadsDirectory() } returns UniFile.fromFile(root)
            every { changes } returns MutableSharedFlow()
        }
        TranslationFolder(
            context = mockk(),
            storageManager = storage,
            provider = NovelDownloadProvider(
                context = mockk(),
                storageManager = storage,
                downloadProvider = DownloadProvider(mockk(), mockk(), libraryPreferences),
                libraryPreferences = libraryPreferences,
                novelPreferences = NovelPreferences(InMemoryPreferenceStore()),
            ),
        )
    }

    private fun chapter(series: EntryId) = TranslatedChapter(series, 7L, "1234", "Title", "Chapter 1", "/c/1")

    @Test
    fun `a manga's translations are kept apart from a novel's of the same source and title`() = runTest {
        val novel = chapter(EntryId.Novel(1L))
        val manga = chapter(EntryId.Manga(1L))

        folder.write(novel, "en", mapOf("a" to "novel"))
        folder.write(manga, "en", mapOf("a" to "manga"))

        folder.read(novel, "en") shouldBe mapOf("a" to "novel")
        folder.read(manga, "en") shouldBe mapOf("a" to "manga")
        File(root, "manga/1234/Title").listFiles().orEmpty().size shouldBe 1
    }

    @Test
    fun `a page processed again takes its earlier file's place, and its chapter's delete takes them all`() =
        runTest {
            val manga = chapter(EntryId.Manga(1L))
            folder.writePage(manga, "en", 3, "old", byteArrayOf(1))
            folder.writePage(manga, "en", 3, "new", byteArrayOf(2))
            folder.writePage(manga, "en", 4, "new", byteArrayOf(4))

            val kept = listOf(folder.readPage(manga, "en", 3, "old"), folder.readPage(manga, "en", 3, "new"))
            folder.delete(manga)

            kept.map { it?.toList() } shouldBe listOf(null, listOf<Byte>(2))
            folder.readPage(manga, "en", 4, "new") shouldBe null
        }
}
