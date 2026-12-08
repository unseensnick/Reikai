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

    private val folder by lazy { newFolder() }

    // A fresh one reads only what is on disk
    private fun newFolder(): TranslationFolder {
        val libraryPreferences = LibraryPreferences(EmittingPreferenceStore())
        val storage = mockk<StorageManager> {
            every { getTranslationsDirectory() } returns UniFile.fromFile(root)
            every { getNovelDownloadsDirectory() } returns UniFile.fromFile(root)
            every { changes } returns MutableSharedFlow()
        }
        return TranslationFolder(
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

    @Test
    fun `a finished chapter keeps its translated name until its translation is deleted`() = runTest {
        val one = chapter(EntryId.Novel(1L))
        val two = one.copy(chapterId = 8L, chapterName = "Chapter 2", chapterUrl = "/c/2")
        folder.finish(one, "en", "One")
        folder.finish(one, "en", null)
        folder.finish(two, "en", null)
        val before = folder.finished(listOf(one, two), "en")

        folder.delete(one)

        before shouldBe mapOf(7L to "One", 8L to "")
        folder.finished(listOf(one, two), "en") shouldBe mapOf(8L to "")
    }

    @Test
    fun `finished chapters are read back from disk by language, until the series' marks are dropped`() = runTest {
        val one = chapter(EntryId.Manga(1L))
        folder.finish(one, "en", "One")
        val reopened = newFolder()
        val read = listOf(reopened.finished(listOf(one), "en"), reopened.finished(listOf(one), "de"))

        reopened.dropFinished(one.owner)

        read shouldBe listOf(mapOf(7L to "One"), emptyMap())
        newFolder().finished(listOf(one), "en") shouldBe emptyMap()
    }

    @Test
    fun `Clear translations takes every record, one already read included`() = runTest {
        val one = chapter(EntryId.Novel(1L))
        val two = one.copy(chapterId = 8L, chapterName = "Chapter 2", chapterUrl = "/c/2")
        folder.finish(one, "en", "One")
        val before = folder.finished(listOf(one, two), "en")

        folder.clearAll()
        // Its folder made again by the next chapter to finish
        folder.finish(two, "en", "Two")

        (before to folder.finished(listOf(one, two), "en")) shouldBe (mapOf(7L to "One") to mapOf(8L to "Two"))
    }
}
