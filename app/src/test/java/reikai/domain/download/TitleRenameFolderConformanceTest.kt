package reikai.domain.download

import android.app.NotificationManager
import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.model.Novel
import reikai.domain.source.ReikaiSourcePreferences
import reikai.novel.download.FakeSharedPreferences
import reikai.novel.download.NovelDownloadManager
import reikai.novel.download.NovelDownloadProvider
import reikai.util.realTimeSourceContacts
import reikai.util.stubUniFileStatics
import reikai.util.testAppScope
import reikai.util.unstubUniFileStatics
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

/**
 * Both types name a download folder by title within its source, so a title change moves the entry's folder only while
 * it is the entry's own. A folder another entry on the source is named onto holds that entry's downloads too.
 */
class TitleRenameFolderConformanceTest {

    @TempDir
    lateinit var root: File

    @BeforeEach
    fun stubStatics() = stubUniFileStatics()

    @AfterEach
    fun restoreStatics() = unstubUniFileStatics()

    @Test
    fun `a vetoed source rename keeps both titles readable through the live source`() = runTest {
        val old = StubSource(1L, "en", "Old")
        val next = old.copy(name = "New")
        val provider = DownloadProvider(
            mockk(),
            mockk { every { getDownloadsDirectory() } returns UniFile.fromFile(root) },
            LibraryPreferences(InMemoryPreferenceStore()),
        )
        val folder = provider.getSourceDirName(old)
        File(root, "$folder/One/Chapter 1").mkdirs()
        File(root, "$folder/Two/Chapter 2").mkdirs()
        provider.useSourceFolder(old)
        provider.moveSourceFolder(old, next) { _, _ -> false } shouldBe false

        provider.findMangaDir("One", next)?.findFile("Chapter 1")?.isDirectory shouldBe true
        provider.findMangaDir("Two", next)?.findFile("Chapter 2")?.isDirectory shouldBe true
        provider.moveSourceFolder(old, next) { _, _ -> true } shouldBe true
        provider.findMangaDir("Two", next)?.findFile("Chapter 2")?.isDirectory shouldBe true
        File(root, folder).exists() shouldBe false
    }

    enum class SourceFolderHold(val moves: Boolean) {
        NOTHING(true),
        CLAIM_ON_OLD_NAME(false),
        CLAIM_ON_NEW_NAME(false),
        OTHER_SOURCE(false),
    }

    /** Moved away from a claim or a source that shares it, the folder takes their downloads out of reach. */
    @ParameterizedTest
    @EnumSource(SourceFolderHold::class)
    fun `a renamed source moves its folder only while nothing else holds it`(hold: SourceFolderHold) = runTest {
        val old = StubSource(1L, "en", "Old")
        val next = old.copy(name = "New")
        val provider = DownloadProvider(
            mockk(),
            mockk { every { getDownloadsDirectory() } returns UniFile.fromFile(root) },
            LibraryPreferences(InMemoryPreferenceStore()),
        )
        val before = provider.getSourceDirName(old)
        val after = provider.getSourceDirName(next)
        File(root, before).mkdirs()
        val guard = openDownloadGuard()
        coEvery { guard.protectedMangaSource(1L, before) } returns (hold == SourceFolderHold.CLAIM_ON_OLD_NAME)
        coEvery { guard.protectedMangaSource(1L, after) } returns (hold == SourceFolderHold.CLAIM_ON_NEW_NAME)
        val others = listOf(old.copy(id = 2L)).filter { hold == SourceFolderHold.OTHER_SOURCE }
        val manager = DownloadManager(
            fileGuard = guard,
            context = mockk(relaxed = true),
            provider = provider,
            cache = mockk(relaxed = true),
            getCategories = mockk(),
            sourceManager = mockk {
                coEvery { getAll() } returns listOf(next) + others
                coEvery { getStubSources() } returns emptyList()
            },
            downloadPreferences = mockk(),
            getManga = mockk(),
            getChapter = mockk(),
            downloader = mockk(),
            pendingDeleter = mockk(),
            sourceTitles = mockk(),
            getChaptersByMangaId = mockk(),
        )
        manager.useSourceFolder(old)

        manager.renameSource(old, next) shouldBe hold.moves

        root.list()!!.toList() shouldBe listOf(if (hold.moves) after else before)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("halves")
    fun `a title change leaves a folder another entry on the source is named onto`(half: TitleRenameHalf) = runTest {
        File(root, "src/Old").mkdirs()

        half.rename(UniFile.fromFile(root)!!, otherTitles = listOf("Old"))

        File(root, "src").list()!!.toSet() shouldBe setOf("Old")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("halves")
    fun `a title change moves a folder only its own entry is named onto`(half: TitleRenameHalf) = runTest {
        File(root, "src/Old").mkdirs()

        half.rename(UniFile.fromFile(root)!!, otherTitles = listOf("Other"))

        File(root, "src").list()!!.toSet() shouldBe setOf("New")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("halves")
    fun `a change of letter case alone renames the folder on a case-blind disk`(half: TitleRenameHalf) = runTest {
        val disk = CaseBlindSourceFolder("Old")

        half.rename(disk.root, otherTitles = emptyList(), newTitle = "OLD")

        disk.names() shouldBe listOf("OLD")
    }

    /** Leaving the page then left every download under the old name, with nothing to move them again. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("halves")
    fun `a title change stopped once the title is stored still moves the folder`(half: TitleRenameHalf) = runTest {
        File(root, "src/Old").mkdirs()
        lateinit var refresh: Job

        refresh = launch {
            half.rename(UniFile.fromFile(root)!!, otherTitles = emptyList()) { refresh.cancel() }
        }
        refresh.join()

        File(root, "src").list()!!.toSet() shouldBe setOf("New")
    }

    /** Storage dodges a name taken since the lookup with "name (1)" and reports success; neither half keeps that. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("halves")
    fun `a title change onto a name taken meanwhile leaves the folder under its old name`(half: TitleRenameHalf) =
        runTest {
            val disk = CaseBlindSourceFolder("Old")
            disk.takenMeanwhile += "New"

            half.rename(disk.root, otherTitles = emptyList())

            disk.names() shouldBe listOf("Old")
        }

    companion object {
        @JvmStatic
        fun halves() = listOf(MangaTitleRenameHalf(), NovelTitleRenameHalf())
    }
}

interface TitleRenameHalf {
    /** Retitles an entry stored as "Old", whose folder sits at `src/Old` under [downloads], to [newTitle]. */
    suspend fun rename(
        downloads: UniFile,
        otherTitles: List<String>,
        newTitle: String = "New",
        onCommit: () -> Unit = {},
    )
}

class MangaTitleRenameHalf : TitleRenameHalf {
    override fun toString() = "manga"

    override suspend fun rename(
        downloads: UniFile,
        otherTitles: List<String>,
        newTitle: String,
        onCommit: () -> Unit,
    ) {
        val manga = Manga.create().copy(id = 1L, source = 1L, title = "Old")
        val sourceFolder = downloads.findFile("src")!!
        val manager = DownloadManager(
            fileGuard = reikai.domain.download.openDownloadGuard(),
            context = mockk(relaxed = true),
            provider = mockk {
                coEvery { findMangaDir("Old", any()) } answers { sourceFolder.findFile("Old") }
                every { getMangaDirName(any()) } answers { firstArg() }
                every { getSourceDirName(any()) } returns "src"
            },
            cache = mockk(relaxed = true),
            getCategories = mockk(),
            sourceManager = mockk {
                coEvery { getOrStub(1L) } returns mockk(relaxed = true)
                coEvery { getAll() } returns emptyList()
                coEvery { getStubSources() } returns emptyList()
            },
            downloadPreferences = mockk(),
            getManga = mockk(),
            getChapter = mockk(),
            downloader = mockk {
                every { queueState } returns MutableStateFlow(emptyList())
                coEvery { awaitQueueRestored() } just runs
            },
            pendingDeleter = mockk(),
            sourceTitles = mockk {
                coEvery { otherMangaTitles(setOf(1L), 1L) } coAnswers
                    { otherTitles.also { yield() } }
            },
            getChaptersByMangaId = mockk(),
        )

        manager.renameManga(manga, newTitle) { true.also { onCommit() } }
    }
}

class NovelTitleRenameHalf : TitleRenameHalf {
    override fun toString() = "novel"

    override suspend fun rename(
        downloads: UniFile,
        otherTitles: List<String>,
        newTitle: String,
        onCommit: () -> Unit,
    ) {
        val novel = Novel.create().copy(id = 1L, source = "src", url = "/n", title = "Old")
        val libraryPreferences = LibraryPreferences(InMemoryPreferenceStore())
        val manager = NovelDownloadManager(
            fileGuard = reikai.domain.download.openDownloadGuard(),
            scope = testAppScope(),
            context = mockk(relaxed = true) {
                every { getSharedPreferences(any(), any()) } returns FakeSharedPreferences()
                every { getSystemService(NotificationManager::class.java) } returns mockk(relaxed = true)
            },
            provider = NovelDownloadProvider(
                context = mockk(),
                storageManager = mockk<StorageManager> {
                    every { getNovelDownloadsDirectory() } returns downloads
                    every { changes } returns MutableSharedFlow()
                },
                downloadProvider = DownloadProvider(mockk(), mockk(), libraryPreferences),
                libraryPreferences = libraryPreferences,
                novelPreferences = NovelPreferences(InMemoryPreferenceStore()),
            ),
            cache = mockk(relaxed = true),
            chapterRepo = mockk(),
            novelRepo = mockk(),
            sourceManager = mockk(),
            installer = mockk(),
            downloadPreferences = DownloadPreferences(InMemoryPreferenceStore()),
            sourcePreferences = ReikaiSourcePreferences(InMemoryPreferenceStore()),
            novelPreferences = NovelPreferences(InMemoryPreferenceStore()),
            saver = mockk(),
            securityPreferences = SecurityPreferences(InMemoryPreferenceStore()),
            adultChecker = mockk(),
            sourceTitles = mockk { coEvery { otherNovelTitles(setOf("src"), 1L) } returns otherTitles },
            getEntryCustomInfo = mockk { coEvery { await(any()) } returns null },
            sourceContacts = realTimeSourceContacts(),
            chapterSaved = { _, _, _ -> },
        )

        val _ = manager.renameNovel(novel, newTitle) { true.also { onCommit() } }
    }
}
