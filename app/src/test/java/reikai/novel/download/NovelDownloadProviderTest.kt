package reikai.novel.download

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadProvider
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.novel.LnSourceIdentity
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import kotlin.time.Instant

/** A novel's downloads on a real disk, named as the manga provider names them. */
class NovelDownloadProviderTest {

    @TempDir
    lateinit var root: File

    @BeforeEach
    fun stubStatics() = stubUniFileStatics()

    @AfterEach
    fun restoreStatics() = unstubUniFileStatics()

    private val libraryPreferences = LibraryPreferences(EmittingPreferenceStore())
    private val novelPreferences = NovelPreferences(EmittingPreferenceStore()).apply {
        seenNovelSources().set(
            mapOf(
                "tachiyomi:123" to LnSourceIdentity(name = "Novel Site", lang = "en"),
                "plugin" to LnSourceIdentity(name = "Plugin Site", lang = "en"),
            ),
        )
    }

    private val provider by lazy {
        NovelDownloadProvider(
            context = mockk(relaxed = true),
            storageManager = mockk<StorageManager> {
                every { getNovelDownloadsDirectory() } returns UniFile.fromFile(root)
            },
            downloadProvider = DownloadProvider(mockk(), mockk(), libraryPreferences),
            libraryPreferences = libraryPreferences,
            novelPreferences = novelPreferences,
        )
    }

    /** The id leads, so the folder is found by it whatever follows; an app catalogue adds its language. */
    @ParameterizedTest(name = "{0} names its new folder {1}")
    @CsvSource("tachiyomi:123, tachiyomi_123 [Novel Site EN]", "plugin, plugin [Plugin Site]", "unknown, unknown")
    fun `a new source folder is named by the id, then the source's name`(source: String, folder: String) {
        provider.sourceDirName(source) shouldBe folder
    }

    /**
     * A bare id is how 0.5.1 named every folder; a name after the id is whatever name the source had then. Preview
     * builds wrote `id (Name)` and `Name (LANG)`, which a plugin whose id is that name must never read as its own.
     */
    @ParameterizedTest(name = "{1} reads the folder {0}: {2}")
    @CsvSource(
        "tachiyomi_123, tachiyomi:123, true",
        "tachiyomi_123 [Old Name EN], tachiyomi:123, true",
        "tachiyomi_123 [Novel Site EN], tachiyomi:12, false",
        "plugin (Plugin Site), plugin, false",
        "plugin (EN), plugin, false",
    )
    fun `a source's folder is found by its id`(folder: String, source: String, found: Boolean) {
        File(root, "$folder/Old Title").mkdirs()
        File(root, "$folder/Old Title/${provider.chapterFileName(chapter)}").writeText("<p>text</p>")

        (provider.readChapter(novel.copy(source = source), chapter) != null) shouldBe found
    }

    /** Every reader has to pick the same one of two folders for one id, or a write lands where reads never look. */
    // Listed named-first, since a disk that lists alphabetically would pass by its order alone
    @Test
    fun `a bare id folder wins over a named one for the same id`() {
        val folders = listOf("tachiyomi_123 [Novel Site EN]", "tachiyomi_123").map { folderName ->
            mockk<UniFile> {
                every { name } returns folderName
                every { isFile } returns false
            }
        }

        sourceFoldersById(folders).getValue("tachiyomi_123").name shouldBe "tachiyomi_123"
    }

    /** A write killed between its two renames leaves the earlier copy aside, and a scan puts it back where it can. */
    @Test
    fun `a deleted chapter does not come back from the copy a killed write set aside`() {
        val _ = provider.writeChapter(novel, chapter, "<p>text</p>")
        val folder = provider.findNovelDir(novel)!!
        val file = File(root, "${novel.source}/${folder.name}/${provider.chapterFileName(chapter)}")
        file.copyTo(File(file.path + ".old"))

        provider.deleteChapters(novel, listOf(chapter))

        provider.recoveredFiles(folder).mapNotNull { it.name } shouldBe emptyList()
    }

    /** The provider keeps the folders it read, so a source folder made outside the app since must not be twinned. */
    @Test
    fun `a write after a source folder appeared outside the app uses that folder`() {
        val plugin = novel.copy(source = "plugin")
        val _ = provider.findNovelDir(plugin)
        File(root, "plugin").mkdirs()

        val _ = provider.writeChapter(plugin, chapter, "<p>text</p>")

        root.list()!!.toList() shouldBe listOf("plugin")
    }

    /** A listing taken before a drop may miss what the drop was for, so it is used once and not kept. */
    @Test
    fun `a listing a drop overtook is read again at the next lookup`() {
        lateinit var provider: NovelDownloadProvider
        var listings = 0
        val downloads = mockk<UniFile>(relaxed = true) {
            every { listFiles() } answers {
                if (++listings == 1) provider.dropFolderMap()
                emptyArray()
            }
        }
        provider = NovelDownloadProvider(
            context = mockk(relaxed = true),
            storageManager = mockk<StorageManager> { every { getNovelDownloadsDirectory() } returns downloads },
            downloadProvider = DownloadProvider(mockk(), mockk(), libraryPreferences),
            libraryPreferences = libraryPreferences,
            novelPreferences = novelPreferences,
        )

        val _ = provider.findNovelDir(novel)
        val _ = provider.findNovelDir(novel)

        listings shouldBe 2
    }

    /** A picked folder's failed listing reads as empty, and making a folder on it would twin the source's own. */
    @Test
    fun `a write whose downloads folder cannot be listed makes no folder`() {
        val unreadable = mockk<UniFile>(relaxed = true) { every { listFiles() } returns null }
        val provider = NovelDownloadProvider(
            context = mockk(relaxed = true),
            storageManager = mockk<StorageManager> { every { getNovelDownloadsDirectory() } returns unreadable },
            downloadProvider = DownloadProvider(mockk(), mockk(), libraryPreferences),
            libraryPreferences = libraryPreferences,
            novelPreferences = novelPreferences,
        )

        val _ = provider.writeChapter(novel, chapter, "<p>text</p>")

        verify(exactly = 0) { unreadable.createDirectory(any()) }
    }

    /** The folder is named once, when it is made, so a source renamed later writes into the one it has. */
    @Test
    fun `a renamed source keeps writing into its folder`() {
        val plugin = novel.copy(source = "plugin")
        val _ = provider.writeChapter(plugin, chapter, "<p>one</p>")
        novelPreferences.seenNovelSources().set(mapOf("plugin" to LnSourceIdentity(name = "New Site")))

        val _ = provider.writeChapter(plugin, chapter.copy(id = 8L, url = "/c/8", name = "Chapter 8"), "<p>two</p>")

        root.list()!!.toList() shouldBe listOf("plugin [Plugin Site]")
    }

    private val novel = Novel.create().copy(id = 1L, source = "src", url = "/n", title = "Old Title")
    private val chapter = NovelChapter(
        id = 7L, novelId = 1L, url = "/c/1", name = "Chapter 1", read = false, bookmark = false,
        lastTextProgress = 0L, chapterNumber = 1.0, sourceOrder = 0L,
        dateFetch = Instant.fromEpochMilliseconds(
            0L,
        ),
        dateUpload = null, page = "",
    )

    @Test
    fun `a chapter downloaded again replaces its earlier file and leaves nothing beside it`() {
        val _ = provider.writeChapter(novel, chapter, "<p>old</p>")

        val _ = provider.writeChapter(novel, chapter, "<p>new</p>")

        (provider.readChapter(novel, chapter) to File(root, "src/Old Title").list()!!.size) shouldBe ("<p>new</p>" to 1)
    }

    @Test
    fun `a renamed novel keeps its downloaded chapters`() {
        val _ = provider.writeChapter(novel, chapter, "<p>text</p>")

        val _ = provider.renameNovel(novel, "New Title")

        provider.readChapter(novel.copy(title = "New Title"), chapter) shouldBe "<p>text</p>"
    }

    @Test
    fun `a renamed novel leaves no folder under its old title`() {
        val _ = provider.writeChapter(novel, chapter, "<p>text</p>")

        val _ = provider.renameNovel(novel, "New Title")

        File(root, "src/Old Title").exists() shouldBe false
    }

    @Test
    fun `deleting chapters removes each one's file`() {
        val chapters = (1L..3L).map { chapter.copy(id = it, url = "/c/$it", name = "Chapter $it") }
        chapters.forEach { val _ = provider.writeChapter(novel, it, "<p>text</p>") }

        provider.deleteChapters(novel, chapters)

        chapters.mapNotNull { provider.readChapter(novel, it) } shouldBe emptyList()
    }

    @Test
    fun `deleting chapters leaves the novel's other chapters`() {
        val other = chapter.copy(id = 8L, url = "/c/8", name = "Chapter 8")
        val _ = provider.writeChapter(novel, chapter, "<p>text</p>")
        val _ = provider.writeChapter(novel, other, "<p>kept</p>")

        provider.deleteChapters(novel, listOf(chapter))

        provider.readChapter(novel, other) shouldBe "<p>kept</p>"
    }

    @Test
    fun `deleting a chapter saved before the non-ASCII setting flipped removes it`() {
        val accented = chapter.copy(name = "Chapitre \u00e9t\u00e9")
        val _ = provider.writeChapter(novel, accented, "<p>text</p>")
        libraryPreferences.disallowNonAsciiFilenames.set(true)

        provider.deleteChapters(novel, listOf(accented))

        provider.readChapter(novel, accented) shouldBe null
    }

    /** Each file-name setting flipped after the download: the name it was written under is still tried. */
    @ParameterizedTest(name = "written with non-ASCII disallowed {0} and the hash {1}")
    @CsvSource("false, false", "false, true", "true, false", "true, true")
    fun `a download is found after both file name settings change`(disallowNonAscii: Boolean, hash: Boolean) {
        libraryPreferences.disallowNonAsciiFilenames.set(disallowNonAscii)
        libraryPreferences.enableChapterNameHash.set(hash)
        val accented = chapter.copy(name = "Chapitre é 1")
        val _ = provider.writeChapter(novel, accented, "<p>text</p>")

        libraryPreferences.disallowNonAsciiFilenames.set(!disallowNonAscii)
        libraryPreferences.enableChapterNameHash.set(!hash)

        provider.readChapter(novel, accented) shouldBe "<p>text</p>"
    }

    /** The old copy stays on disk under the name it was written with, so the current name has to win. */
    @Test
    fun `a chapter downloaded again after a setting change reads the new copy`() {
        val _ = provider.writeChapter(novel, chapter, "<p>old</p>")
        libraryPreferences.enableChapterNameHash.set(true)

        val _ = provider.writeChapter(novel, chapter, "<p>new</p>")

        provider.readChapter(novel, chapter) shouldBe "<p>new</p>"
    }
}
