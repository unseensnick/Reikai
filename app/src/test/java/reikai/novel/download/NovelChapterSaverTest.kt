package reikai.novel.download

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadProvider
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.novel.source.NovelSource
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import kotlin.time.Instant

/**
 * Saves on a real disk with the chapter name hash off, where two chapters of one name share one file. Manga's
 * downloader keeps the first folder written under a name, and a novel's first saved copy is kept the same way.
 */
class NovelChapterSaverTest {

    @TempDir
    lateinit var root: File

    @BeforeEach
    fun stubStatics() = stubUniFileStatics()

    @AfterEach
    fun restoreStatics() = unstubUniFileStatics()

    private val libraryPreferences = LibraryPreferences(EmittingPreferenceStore())

    private val provider by lazy {
        NovelDownloadProvider(
            context = mockk(),
            storageManager = mockk<StorageManager> {
                every { getNovelDownloadsDirectory() } returns UniFile.fromFile(root)
                every { changes } returns MutableSharedFlow()
            },
            downloadProvider = DownloadProvider(mockk(), mockk(), libraryPreferences),
            libraryPreferences = libraryPreferences,
            novelPreferences = NovelPreferences(InMemoryPreferenceStore()),
        )
    }

    private val novel = Novel.create().copy(id = 1L, source = "src", url = "/n", title = "Title")
    private val first = chapter(id = 7L, url = "/c/1")
    private val second = chapter(id = 8L, url = "/c/2")

    private val guard = reikai.domain.download.openDownloadGuard()
    private val saver by lazy {
        NovelChapterSaver(
            fileGuard = guard,
            provider = provider,
            cache = mockk(relaxed = true),
            imageRequests = mockk { coEvery { forSource(any()) } returns mockk() },
            chapterRepo = mockk<NovelChapterRepository> { coEvery { getByNovelId(1L) } returns listOf(first, second) },
        )
    }
    private val source = mockk<NovelSource> {
        every { id } returns "src"
        every { site } returns "https://example.org"
    }

    @Test
    fun `a page fetch cannot overwrite a retained file even with no active sibling`() = runTest {
        val alone = first.copy(name = "Held")
        saver.write(novel, alone, "kept") shouldBe NovelChapterSaver.SaveResult.SAVED
        coEvery { guard.inspect(any(), any(), any()) } returns
            reikai.domain.download.DownloadProtection(emptySet(), setOf(alone.id))

        saver.write(novel, alone, "overwritten") shouldBe NovelChapterSaver.SaveResult.FAILED
        provider.readChapter(novel, alone) shouldBe "kept"
    }

    @Test
    fun `a download given a name of its own leaves the retained file with the plain name`() = runTest {
        val alone = first.copy(name = "Held")
        val _ = saver.write(novel, alone, "kept")
        coEvery { guard.inspect(any(), any(), any()) } returns reikai.domain.download.DownloadProtection(
            emptySet(),
            setOf(alone.id),
            destinations = mapOf(alone.id to "Held_own.html"),
        )

        saver.write(novel, alone, "new") shouldBe NovelChapterSaver.SaveResult.SAVED

        root.walk().filter { it.isFile }.associate { it.name to it.readText() } shouldBe
            mapOf("Held.html" to "kept", "Held_own.html" to "new")
    }

    @Test
    fun `a chapter sharing a downloaded chapter's name leaves that download alone`() = runTest {
        val _ = saver.save(novel, first, source, "<p>first</p>")

        val _ = saver.save(novel, second, source, "<p>second</p>")

        provider.readChapter(novel, first) shouldBe "<p>first</p>"
    }

    @Test
    fun `a chapter sharing a downloaded chapter's name reports the name taken`() = runTest {
        val _ = saver.save(novel, first, source, "<p>first</p>")

        saver.save(novel, second, source, "<p>second</p>") shouldBe NovelChapterSaver.SaveResult.NAME_TAKEN
    }

    /** A page fetch replaces a chapter's own text, which only a name no other chapter has can say is its own. */
    @Test
    fun `a chapter whose name no other chapter has replaces its own download`() = runTest {
        val alone = second.copy(name = "Another name")
        val _ = saver.save(novel, alone, source, "<p>old</p>")

        val _ = saver.save(novel, alone, source, "<p>new</p>")

        provider.readChapter(novel, alone) shouldBe "<p>new</p>"
    }

    /** The reader shows a .txt chapter as written, so a tag in its prose is text and names nothing to fetch. */
    @Test
    fun `a plain-text chapter is saved as it came, tag-like text included`() = runTest {
        val text = "a & b <img src=\"x.png\">"

        saver.prepare(mockk { every { id } returns "src" }, text, "/c/1.txt") shouldBe text
    }

    private fun chapter(id: Long, url: String) = NovelChapter(
        id = id, novelId = 1L, url = url, name = "Chapter", read = false, bookmark = false,
        lastTextProgress = 0L, chapterNumber = 1.0, sourceOrder = 0L,
        dateFetch = Instant.fromEpochMilliseconds(
            0L,
        ),
        dateUpload = null, page = "",
    )
}
