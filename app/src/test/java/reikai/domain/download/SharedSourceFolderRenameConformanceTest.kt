package reikai.domain.download

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.util.storage.DiskUtil
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.novel.LnSourceIdentity
import reikai.domain.novel.NovelPreferences
import reikai.domain.source.SourceTitlesRepository
import reikai.novel.download.NovelDownloadProvider
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

/**
 * Two sources of one name and language read one download folder, on both types. A rename of one moves its own
 * titles to its new folder and leaves the shared folder, and the other source's titles, where they are.
 */
class SharedSourceFolderRenameConformanceTest {

    @TempDir
    lateinit var root: File

    @BeforeEach
    fun stubStatics() {
        stubUniFileStatics()
        mockkObject(DiskUtil)
        every { DiskUtil.getAvailableStorageSpace(any<UniFile>()) } returns Long.MAX_VALUE
    }

    @AfterEach
    fun restoreStatics() {
        unstubUniFileStatics()
        unmockkObject(DiskUtil)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("halves")
    fun `a renamed source moves only its own titles out of a folder it shares`(half: SharedFolderRenameHalf) =
        runTest {
            File(root, "Foo (EN)/Mine/c1").apply { parentFile!!.mkdirs() }.writeText("1")
            File(root, "Foo (EN)/Theirs/c2").apply { parentFile!!.mkdirs() }.writeText("2")
            val ownTitles = object : SourceTitlesRepository {
                override suspend fun otherMangaTitles(sourceIds: Collection<Long>, mangaId: Long) =
                    if (1L in sourceIds) listOf("Mine") else emptyList()
                override suspend fun otherNovelTitles(sources: Collection<String>, novelId: Long) =
                    if ("tachiyomi:1" in sources) listOf("Mine") else emptyList()
            }

            with(half) { renameFooToFoo2(UniFile.fromFile(root)!!, ownTitles) }

            listOf("Foo2 (EN)/Mine/c1", "Foo (EN)/Theirs/c2").map { File(root, it).isFile } shouldBe listOf(true, true)
        }

    /**
     * The source manager keeps the old name on record while this is false, so the next launch moves the rest. The
     * novel half keeps its old label instead, which NovelDownloadProviderTest drives through a restart.
     */
    @Test
    fun `a manga move out of a shared folder stopped at the free-space floor reports titles left`() = runTest {
        File(root, "Foo (EN)/Mine/c1").apply { parentFile!!.mkdirs() }.writeText("1")
        File(root, "Foo (EN)/Theirs/c2").apply { parentFile!!.mkdirs() }.writeText("2")
        every { DiskUtil.getAvailableStorageSpace(any<UniFile>()) } returns 0L
        val ownTitles = mockk<SourceTitlesRepository> {
            coEvery { otherMangaTitles(any(), any()) } returns listOf("Mine")
        }

        MangaSharedFolderRenameHalf().rename(UniFile.fromFile(root)!!, ownTitles) shouldBe false
    }

    /** Neither source may take the other's titles, though each finds the other already renamed. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("halves")
    fun `two sources sharing a folder renamed apart in one pass each take their own titles`(
        half: SharedFolderRenameHalf,
    ) = runTest {
        File(root, "Foo (EN)/Mine/c1").apply { parentFile!!.mkdirs() }.writeText("1")
        File(root, "Foo (EN)/Theirs/c2").apply { parentFile!!.mkdirs() }.writeText("2")
        val ownTitles = object : SourceTitlesRepository {
            override suspend fun otherMangaTitles(sourceIds: Collection<Long>, mangaId: Long) =
                if (1L in sourceIds) listOf("Mine") else listOf("Theirs")
            override suspend fun otherNovelTitles(sources: Collection<String>, novelId: Long) =
                if ("tachiyomi:1" in sources) listOf("Mine") else listOf("Theirs")
        }

        with(half) { renameBothApart(UniFile.fromFile(root)!!, ownTitles) }

        listOf("Foo2 (EN)/Mine/c1", "Bar (EN)/Theirs/c2").map { File(root, it).isFile } shouldBe listOf(true, true)
    }

    /**
     * A rename the move never finished is left unrecorded on both types, so the next launch tries it again: the
     * manga stub keeps its old name, the novel source its old folder label.
     */
    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("unfinishedRenames")
    fun `a source rename whose folder cannot be read or renamed stays unrecorded`(
        half: SharedFolderRenameHalf,
        case: String,
    ) = runTest {
        val downloads = when (case) {
            "no downloads folder" -> null
            "an unreadable downloads folder" -> mockk<UniFile> { every { listFiles() } returns null }
            else -> unrenameable()
        }

        with(half) { recordsLoneRename(downloads) } shouldBe false
    }

    /** Recorded, so the next launch does not try the same rename the taken name refuses every time. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("halves")
    fun `a source rename onto a name another folder holds is recorded and leaves the folder`(
        half: SharedFolderRenameHalf,
    ) = runTest {
        File(root, "Foo (EN)/Mine/c1").apply { parentFile!!.mkdirs() }.writeText("1")
        File(root, "Foo2 (EN)/Other/c2").apply { parentFile!!.mkdirs() }.writeText("2")

        val recorded = with(half) { recordsLoneRename(UniFile.fromFile(root)) }

        (recorded to File(root, "Foo (EN)/Mine/c1").isFile) shouldBe (true to true)
    }

    /** A downloads folder holding source 1's "Foo (EN)", whose rename the provider refuses. */
    private fun unrenameable(): UniFile {
        val root = mockk<UniFile> {
            every { uri } returns mockk()
            every { findFile(any()) } returns null
        }
        val folder = mockk<UniFile> {
            every { name } returns "Foo (EN)"
            every { isDirectory } returns true
            every { parentFile } returns root
            every { renameTo(any()) } returns false
        }
        every { root.listFiles() } returns arrayOf(folder)
        return root
    }

    companion object {
        @JvmStatic
        fun halves() = listOf(MangaSharedFolderRenameHalf(), NovelSharedFolderRenameHalf())

        @JvmStatic
        fun unfinishedRenames() = halves().flatMap { half ->
            listOf("no downloads folder", "an unreadable downloads folder", "a rename that fails")
                .map { Arguments.of(half, it) }
        }
    }
}

interface SharedFolderRenameHalf {
    /** Renames source 1 from "Foo" to "Foo2"; source 2, also "Foo" in English, keeps its name. */
    suspend fun TestScope.renameFooToFoo2(downloads: UniFile, ownTitles: SourceTitlesRepository)

    /** Renames source 1, which shares its folder with no one, from "Foo" to "Foo2": whether the rename is recorded. */
    suspend fun TestScope.recordsLoneRename(downloads: UniFile?): Boolean

    /** Renames source 1 from "Foo" to "Foo2" and source 2 from "Foo" to "Bar", both in one pass. */
    suspend fun TestScope.renameBothApart(downloads: UniFile, ownTitles: SourceTitlesRepository)
}

class MangaSharedFolderRenameHalf : SharedFolderRenameHalf {
    override fun toString() = "manga"

    private val foo1 = StubSource(id = 1L, lang = "en", name = "Foo")
    private val foo2 = StubSource(id = 2L, lang = "en", name = "Foo")

    override suspend fun TestScope.renameFooToFoo2(downloads: UniFile, ownTitles: SourceTitlesRepository) {
        rename(downloads, ownTitles)
    }

    override suspend fun TestScope.recordsLoneRename(downloads: UniFile?) =
        rename(downloads, mockk(relaxed = true), shared = false)

    /** The source manager renames one stub at a time, each against the names the stubs still have on record. */
    override suspend fun TestScope.renameBothApart(downloads: UniFile, ownTitles: SourceTitlesRepository) {
        val renamed1 = foo1.copy(name = "Foo2")
        val renamed2 = foo2.copy(name = "Bar")
        val manager =
            manager(downloads, ownTitles, installed = listOf(renamed1, renamed2), recorded = listOf(foo1, foo2))
        manager.renameSource(foo1, renamed1)
        manager.renameSource(foo2, renamed2)
    }

    /** Whether the move finished, which decides whether the source manager records the new name. */
    suspend fun rename(downloads: UniFile?, ownTitles: SourceTitlesRepository, shared: Boolean = true): Boolean {
        val renamed = foo1.copy(name = "Foo2")
        val others = listOf(foo2).filter { shared }
        return manager(downloads, ownTitles, installed = listOf(renamed) + others, recorded = listOf(foo1) + others)
            .renameSource(foo1, renamed)
    }

    /** [recorded] is every stub on record; the source manager's own list leaves out the installed ones. */
    private fun manager(
        downloads: UniFile?,
        ownTitles: SourceTitlesRepository,
        installed: List<StubSource>,
        recorded: List<StubSource>,
    ) = DownloadManager(
        context = mockk(relaxed = true),
        provider = mockk {
            every { downloadsDir } returns downloads
            every { getSourceDirName(any()) } answers { firstArg<StubSource>().toString() }
            every { getMangaDirName(any()) } answers { firstArg() }
        },
        cache = mockk(relaxed = true),
        getCategories = mockk(),
        sourceManager = mockk {
            coEvery { getAll() } returns installed
            coEvery { getStubSources() } returns recorded.filterNot { stub -> installed.any { it.id == stub.id } }
        },
        downloadPreferences = mockk(),
        getManga = mockk(),
        getChapter = mockk(),
        downloader = mockk { every { queueState } returns MutableStateFlow(emptyList()) },
        pendingDeleter = mockk(),
        sourceTitles = ownTitles,
        getChaptersByMangaId = mockk(),
        stubSources = mockk { every { subscribeAll() } returns flowOf(recorded) },
    )
}
class NovelSharedFolderRenameHalf : SharedFolderRenameHalf {
    override fun toString() = "novel"

    override suspend fun TestScope.renameFooToFoo2(downloads: UniFile, ownTitles: SourceTitlesRepository) {
        val libraryPreferences = LibraryPreferences(EmittingPreferenceStore())
        val novelPreferences = NovelPreferences(EmittingPreferenceStore())
        fun seen(name: String) = novelPreferences.seenNovelSources().set(
            mapOf(
                "tachiyomi:1" to LnSourceIdentity(name = name, lang = "en"),
                "tachiyomi:2" to LnSourceIdentity(name = "Foo", lang = "en"),
            ),
        )
        seen("Foo")
        NovelDownloadProvider(
            scope = CoroutineScope(StandardTestDispatcher(testScheduler)),
            context = mockk(relaxed = true),
            storageManager = mockk<StorageManager> {
                every { getNovelDownloadsDirectory() } returns downloads
                every { changes } returns MutableSharedFlow()
            },
            downloadProvider = DownloadProvider(mockk(), mockk(), libraryPreferences),
            libraryPreferences = libraryPreferences,
            novelPreferences = novelPreferences,
            sourceTitles = ownTitles,
        )
        advanceUntilIdle()

        seen("Foo2")
        advanceUntilIdle()
    }

    /** One change to the seen record carries both renames, as a catalogue update does. */
    override suspend fun TestScope.renameBothApart(downloads: UniFile, ownTitles: SourceTitlesRepository) {
        val libraryPreferences = LibraryPreferences(EmittingPreferenceStore())
        val novelPreferences = NovelPreferences(EmittingPreferenceStore())
        fun seen(first: String, second: String) = novelPreferences.seenNovelSources().set(
            mapOf(
                "tachiyomi:1" to LnSourceIdentity(name = first, lang = "en"),
                "tachiyomi:2" to LnSourceIdentity(name = second, lang = "en"),
            ),
        )
        seen("Foo", "Foo")
        NovelDownloadProvider(
            scope = CoroutineScope(StandardTestDispatcher(testScheduler)),
            context = mockk(relaxed = true),
            storageManager = mockk<StorageManager> {
                every { getNovelDownloadsDirectory() } returns downloads
                every { changes } returns MutableSharedFlow()
            },
            downloadProvider = DownloadProvider(mockk(), mockk(), libraryPreferences),
            libraryPreferences = libraryPreferences,
            novelPreferences = novelPreferences,
            sourceTitles = ownTitles,
        )
        advanceUntilIdle()

        seen("Foo2", "Bar")
        advanceUntilIdle()
    }

    /** The label is what the next launch compares against, and a source left unfinished keeps its old one. */
    override suspend fun TestScope.recordsLoneRename(downloads: UniFile?): Boolean {
        val libraryPreferences = LibraryPreferences(EmittingPreferenceStore())
        val novelPreferences = NovelPreferences(EmittingPreferenceStore()).apply {
            seenNovelSources().set(mapOf("tachiyomi:1" to LnSourceIdentity(name = "Foo", lang = "en")))
        }
        val provider = NovelDownloadProvider(
            scope = CoroutineScope(StandardTestDispatcher(testScheduler)),
            context = mockk(relaxed = true),
            storageManager = mockk<StorageManager> {
                every { getNovelDownloadsDirectory() } returns downloads
                every { changes } returns MutableSharedFlow()
            },
            downloadProvider = DownloadProvider(mockk(), mockk(), libraryPreferences),
            libraryPreferences = libraryPreferences,
            novelPreferences = novelPreferences,
            sourceTitles = mockk(relaxed = true),
        )

        return "tachiyomi:1" !in provider.renameSourceFolders(listOf("tachiyomi:1"), { "Foo (EN)" }, { "Foo2 (EN)" })
    }
}
