package reikai.domain.download

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.Source
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.ParameterizedRobolectricTestRunner.Parameters
import reikai.domain.library.StoredType
import reikai.domain.novel.LnSourceIdentity
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.source.ReikaiSourcePreferences
import reikai.novel.download.FakeSharedPreferences
import reikai.novel.download.NovelDownloadManager
import reikai.novel.download.NovelDownloadProvider
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.storage.FakeSafProvider
import reikai.storage.FakeSafProvider.ChildListingFault
import reikai.util.AppScopeRule
import reikai.util.byIdsFromById
import reikai.util.realTimeSourceContacts
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import kotlin.time.Instant

/**
 * Both download engines drop a series folder once its last chapter goes, and a source folder once its last
 * series goes, and a picked folder's failed listing reads as empty. Neither may take that word for it: the
 * folder goes only on a listing trusted whole, or a provider hiccup deletes every other download beside it.
 * Nor may a series delete take a folder another entry on its source is named onto.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class EmptiedFolderDeleteConformanceTest(private val half: Half) {

    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val appScopes = AppScopeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var downloads: File

    @Before
    fun setUp() {
        FakeSafProvider.install(context, tmp.root)
        downloads = tmp.newFolder("Reikai", "downloads")
    }

    private fun picked(): UniFile = FakeSafProvider.picked(context, downloads)

    @Test
    fun `a busy sibling folder does not stall a chapter or series delete`() = runTest {
        half.chapter(downloads, "Ch 1")
        half.chapter(downloads, "Ch 2")
        File(downloads, "${half.sourceFolder}/Other/Ch 1").mkdirs()
        val type = if (half is MangaHalf) StoredType.MANGA else StoredType.NOVELS
        withContext(Dispatchers.Default) {
            withTimeout(10_000) {
                withChapterFiles(type, "Other") {
                    half.deleteChapter(context, picked(), "Ch 1")
                    half.hasChapter(downloads, "Ch 1") shouldBe false
                    half.deleteSeries(context, picked())
                    half.hasChapter(downloads, "Ch 2") shouldBe false
                }
            }
        }
    }

    @Test
    fun `deleting a chapter while the series folder lists short keeps the series' other chapter`() = runTest {
        half.chapter(downloads, "Ch 1")
        half.chapter(downloads, "Ch 2")
        FakeSafProvider.faultedFolder = File(downloads, "${half.sourceFolder}/Title")
        FakeSafProvider.childListingFaults += ChildListingFault.Throw

        half.deleteChapter(context, picked(), "Ch 1")

        (half.hasChapter(downloads, "Ch 1") to half.hasChapter(downloads, "Ch 2")) shouldBe (false to true)
    }

    @Test
    fun `deleting the last chapter takes the series folder with it`() = runTest {
        half.chapter(downloads, "Ch 1")

        half.deleteChapter(context, picked(), "Ch 1")

        File(downloads, "${half.sourceFolder}/Title").exists() shouldBe false
    }

    @Test
    fun `deleting a series while the source folder lists short keeps the source's other series`() = runTest {
        half.chapter(downloads, "Ch 1")
        val sourceFolder = File(downloads, half.sourceFolder)
        File(sourceFolder, "Other/Ch 1").mkdirs()
        FakeSafProvider.faultedFolder = sourceFolder
        FakeSafProvider.childListingFaults += ChildListingFault.Throw

        half.deleteSeries(context, picked())

        (File(sourceFolder, "Title").exists() to File(sourceFolder, "Other").exists()) shouldBe (false to true)
    }

    /** The check whose folder it is and the delete are one look: a second could find what the first one missed. */
    @Test
    fun `deleting a series whose folder the first look misses keeps another entry's chapters`() = runTest {
        half.chapter(downloads, "Ch 2")
        val folder = File(downloads, "${half.sourceFolder}/Title")
        var looks = 0
        FakeSafProvider.onCall = { call, target ->
            if (call == "queryDocument" && target == folder && ++looks == 1) error("provider died")
        }

        half.deleteSeries(context, picked(), otherTitles = listOf("TITLE"))
        FakeSafProvider.onCall = null

        (looks > 0) shouldBe true
        half.hasChapter(downloads, "Ch 2") shouldBe true
    }

    // Folders are named by sanitized title and found ignoring case, so "TITLE" lands in Title's folder.
    @Test
    fun `deleting a series whose folder another entry is named onto keeps that entry's chapters`() = runTest {
        half.chapter(downloads, "Ch 1")
        half.chapter(downloads, "Ch 2")

        half.deleteSeries(context, picked(), otherTitles = listOf("TITLE"))

        (half.hasChapter(downloads, "Ch 1") to half.hasChapter(downloads, "Ch 2")) shouldBe (false to true)
    }

    // Two sources of one name and language write into one source folder, so their series folders meet too.
    @Test
    fun `deleting a series whose folder a same-named source's entry shares keeps that entry's chapters`() = runTest {
        assumeTrue("novel source folders are named by id, so no two sources share one", half.sharesSourceFolder)
        half.chapter(downloads, "Ch 1")
        half.chapter(downloads, "Ch 2")

        half.deleteSeries(context, picked(), sharerTitles = listOf("Title"))

        (half.hasChapter(downloads, "Ch 1") to half.hasChapter(downloads, "Ch 2")) shouldBe (false to true)
    }

    @Test
    fun `deleting a series whose folder holds an unavailable chapter's download keeps that download`() = runTest {
        half.chapter(downloads, "Ch 1")
        half.chapter(downloads, "Ch 2")

        half.deleteSeries(context, picked(), holdsUnavailable = true)

        (half.hasChapter(downloads, "Ch 1") to half.hasChapter(downloads, "Ch 2")) shouldBe (false to true)
    }

    /** Files no chapter lists any more: a download under an earlier title, or one a killed save left half written. */
    @Test
    fun `deleting a series that keeps an unavailable chapter's download takes the files no chapter names`() = runTest {
        half.chapter(downloads, "Ch 1")
        half.chapter(downloads, "Ch 2")
        half.chapter(downloads, "Ch 1 Old title")

        half.deleteSeries(context, picked(), holdsUnavailable = true)

        listOf("Ch 1", "Ch 2", "Ch 1 Old title").filter { half.hasChapter(downloads, it) } shouldBe listOf("Ch 2")
    }

    @Test
    fun `deleting a series whose unavailable chapter has no download takes the emptied folder`() = runTest {
        half.chapter(downloads, "Ch 1")
        half.chapter(downloads, "Ch 1 Old title")

        half.deleteSeries(context, picked(), holdsUnavailable = true)

        File(downloads, "${half.sourceFolder}/Title").exists() shouldBe false
    }

    @Test
    fun `a retitled chapter's download takes the new name, unless an unavailable chapter holds the file`() = runTest {
        half.chapter(downloads, "Ch 1")
        half.chapter(downloads, "Ch 2")

        half.renameChapter(context, picked(), "Ch 1", "Ch 1 New", held = false)
        half.renameChapter(context, picked(), "Ch 2", "Ch 2 New", held = true)

        listOf("Ch 1", "Ch 1 New", "Ch 2", "Ch 2 New").filter { half.hasChapter(downloads, it) } shouldBe
            listOf("Ch 1 New", "Ch 2")
    }

    @Test
    fun `a retitled chapter saved as an archive keeps its ending`() = runTest {
        assumeTrue("novel chapters have one ending", half is MangaHalf)
        val folder = File(downloads, "${half.sourceFolder}/Title").apply { mkdirs() }
        File(folder, "Ch 1.cbz").writeText("archive")

        half.renameChapter(context, picked(), "Ch 1", "Ch 1 New", held = false)

        folder.list()!!.toList() shouldBe listOf("Ch 1 New.cbz")
    }

    @Test
    fun `deleting the last series takes the source folder with it`() = runTest {
        half.chapter(downloads, "Ch 1")

        half.deleteSeries(context, picked())

        File(downloads, half.sourceFolder).exists() shouldBe false
    }

    companion object {
        @JvmStatic
        @Parameters(name = "{0}")
        fun halves() = listOf(arrayOf(MangaHalf()), arrayOf(NovelHalf()))
    }

    /** One engine over the folder `<sourceFolder>/Title` under the picked downloads root. */
    interface Half {
        /** The source's folder, as the engine names it. */
        val sourceFolder: String

        /** Whether a second source of the same name and language writes into the same source folder. */
        val sharesSourceFolder: Boolean

        fun chapter(downloads: File, name: String)
        fun hasChapter(downloads: File, name: String): Boolean
        suspend fun deleteChapter(context: Context, downloads: UniFile, name: String)

        /** Follows a retitle of [from] to [to], whose file an unavailable chapter owns when [held]. */
        suspend fun renameChapter(context: Context, downloads: UniFile, from: String, to: String, held: Boolean)

        /**
         * Deletes the series owning `Ch 1`, while [otherTitles] are the other entries on its source and [sharerTitles]
         * the entries on a second source of the same name and language.
         */
        suspend fun deleteSeries(
            context: Context,
            downloads: UniFile,
            otherTitles: List<String> = emptyList(),
            sharerTitles: List<String> = emptyList(),
            holdsUnavailable: Boolean = false,
        )
    }

    class MangaHalf : Half {
        override fun toString() = "manga"
        override val sourceFolder = "src (EN)"
        override val sharesSourceFolder = true

        private val manga = Manga.create().copy(id = 1L, source = 1L, title = "Title")
        private val source: Source = StubSource(id = 1L, lang = "en", name = "src")

        override fun chapter(downloads: File, name: String) {
            File(downloads, "$sourceFolder/Title/$name/001.jpg").apply { parentFile!!.mkdirs() }.writeText("page")
        }

        override fun hasChapter(downloads: File, name: String) = File(downloads, "$sourceFolder/Title/$name").exists()

        override suspend fun deleteChapter(context: Context, downloads: UniFile, name: String) {
            manager(context, downloads).deleteChapters(listOf(chapterRow(name)), manga, source)
        }

        override suspend fun renameChapter(
            context: Context,
            downloads: UniFile,
            from: String,
            to: String,
            held: Boolean,
        ) {
            val row = chapterRow(from)
            manager(context, downloads, held = setOfNotNull(row.id.takeIf { held }))
                .renameChapter(source, manga, row, row.copy(name = to))
        }

        override suspend fun deleteSeries(
            context: Context,
            downloads: UniFile,
            otherTitles: List<String>,
            sharerTitles: List<String>,
            holdsUnavailable: Boolean,
        ) {
            manager(context, downloads, mapOf(1L to otherTitles, 2L to sharerTitles), holdsUnavailable)
                .deleteManga(manga, source)
        }

        private fun chapterRow(name: String) = Chapter.create().copy(
            id = name.hashCode().toLong(),
            name = name,
            url = name,
        )

        private fun manager(
            context: Context,
            downloads: UniFile,
            titles: Map<Long, List<String>> = emptyMap(),
            holdsUnavailable: Boolean = false,
            held: Set<Long> = emptySet(),
        ): DownloadManager {
            val libraryPreferences = LibraryPreferences(InMemoryPreferenceStore())
            val storage = mockk<StorageManager> {
                every { getDownloadsDirectory() } returns downloads
                every { changes } returns MutableSharedFlow()
            }
            return DownloadManager(
                fileGuard = openDownloadGuard().apply {
                    coEvery { protectedFolder(any(), any()) } returns holdsUnavailable
                    coEvery { unclaimed(any(), any(), any()) } answers {
                        thirdArg<List<UniFile>>().filterNot { it.name.orEmpty().startsWith("Ch 2") }
                    }
                    coEvery { inspect(any(), any(), any()) } returns DownloadProtection(emptySet(), held)
                },
                context = context,
                provider = DownloadProvider(context, storage, libraryPreferences),
                cache = mockk(relaxed = true),
                getCategories = mockk(),
                sourceManager = mockk {
                    coEvery { getOrStub(1L) } returns source
                    coEvery { getAll() } returns listOf(source)
                    coEvery { getStubSources() } returns listOf(StubSource(id = 2L, lang = "en", name = "src"))
                },
                downloadPreferences = DownloadPreferences(InMemoryPreferenceStore()),
                getManga = mockk(),
                getChapter = mockk(),
                downloader = mockk(relaxed = true) { every { queueState } returns MutableStateFlow(emptyList()) },
                pendingDeleter = mockk(),
                sourceTitles = mockk {
                    coEvery { otherMangaTitles(any(), 1L) } answers
                        { firstArg<Collection<Long>>().flatMap { titles[it].orEmpty() } }
                },
                getChaptersByMangaId = mockk { coEvery { await(1L, any()) } returns listOf(chapterRow("Ch 1")) },
            )
        }
    }

    class NovelHalf : Half {
        override fun toString() = "novel"
        override val sourceFolder = "tachiyomi_1 [src EN]"
        override val sharesSourceFolder = false

        private val novel = Novel.create().copy(id = 1L, source = "tachiyomi:1", url = "/n", title = "Title")

        // Unconfined, so the launch deleteChapters makes runs to its end inside the call: nothing in it suspends.
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        override fun chapter(downloads: File, name: String) {
            File(downloads, "$sourceFolder/Title/$name.html").apply { parentFile!!.mkdirs() }.writeText("<p>text</p>")
        }

        override fun hasChapter(downloads: File, name: String) = File(
            downloads,
            "$sourceFolder/Title/$name.html",
        ).exists()

        override suspend fun deleteChapter(context: Context, downloads: UniFile, name: String) {
            manager(context, downloads).deleteChapters(listOf(chapterRow(name)))
        }

        override suspend fun renameChapter(
            context: Context,
            downloads: UniFile,
            from: String,
            to: String,
            held: Boolean,
        ) {
            val row = chapterRow(from)
            manager(context, downloads, held = setOfNotNull(row.id.takeIf { held }))
                .renameChapter(novel, row, row.copy(name = to))
        }

        override suspend fun deleteSeries(
            context: Context,
            downloads: UniFile,
            otherTitles: List<String>,
            sharerTitles: List<String>,
            holdsUnavailable: Boolean,
        ) {
            manager(
                context,
                downloads,
                mapOf("tachiyomi:1" to otherTitles, "tachiyomi:2" to sharerTitles),
                holdsUnavailable,
            ).awaitDeleteNovel(novel)
        }

        private fun chapterRow(name: String) = NovelChapter(
            id = name.hashCode().toLong(), novelId = 1L, url = "/c/$name", name = name, read = false, bookmark = false,
            lastTextProgress = 0L, chapterNumber = 1.0, sourceOrder = 0L,
            dateFetch = Instant.fromEpochMilliseconds(0L), dateUpload = null, page = "",
        )

        private fun manager(
            context: Context,
            downloads: UniFile,
            titles: Map<String, List<String>> = emptyMap(),
            holdsUnavailable: Boolean = false,
            held: Set<Long> = emptySet(),
        ): NovelDownloadManager {
            val libraryPreferences = LibraryPreferences(InMemoryPreferenceStore())
            val novelPreferences = NovelPreferences(EmittingPreferenceStore()).apply {
                seenNovelSources().set(
                    mapOf(
                        "tachiyomi:1" to LnSourceIdentity(name = "src", lang = "en"),
                        "tachiyomi:2" to LnSourceIdentity(name = "src", lang = "en"),
                    ),
                )
            }
            val appContext = mockk<Context>(relaxed = true) {
                every { getSharedPreferences(any(), any()) } returns FakeSharedPreferences()
                every { getSystemService(NotificationManager::class.java) } returns mockk(relaxed = true)
                every { contentResolver } returns context.contentResolver
            }
            return NovelDownloadManager(
                fileGuard = openDownloadGuard().apply {
                    coEvery { protectedFolder(any(), any()) } returns holdsUnavailable
                    coEvery { unclaimed(any(), any(), any()) } answers {
                        thirdArg<List<UniFile>>().filterNot { it.name.orEmpty().startsWith("Ch 2") }
                    }
                    coEvery { inspect(any(), any(), any()) } returns DownloadProtection(emptySet(), held)
                },
                scope = scope,
                context = appContext,
                provider = NovelDownloadProvider(
                    context = context,
                    storageManager = mockk<StorageManager> {
                        every { getNovelDownloadsDirectory() } returns downloads
                        every { changes } returns MutableSharedFlow()
                    },
                    downloadProvider = DownloadProvider(mockk(), mockk(), libraryPreferences),
                    libraryPreferences = libraryPreferences,
                    novelPreferences = novelPreferences,
                ),
                cache = mockk(relaxed = true),
                chapterRepo = mockk { coEvery { getByNovelId(1L) } returns listOf(chapterRow("Ch 1")) },
                novelRepo = mockk<NovelRepository> {
                    byIdsFromById()
                    coEvery { getById(1L) } returns novel
                },
                sourceManager = mockk(),
                installer = mockk(),
                downloadPreferences = DownloadPreferences(InMemoryPreferenceStore()),
                sourcePreferences = ReikaiSourcePreferences(InMemoryPreferenceStore()),
                novelPreferences = novelPreferences,
                saver = mockk(),
                securityPreferences = SecurityPreferences(InMemoryPreferenceStore()),
                adultChecker = mockk(),
                sourceTitles = mockk {
                    coEvery { otherNovelTitles(any(), 1L) } answers {
                        firstArg<Collection<String>>().flatMap { titles[it].orEmpty() }
                    }
                },
                getEntryCustomInfo = mockk(),
                sourceContacts = realTimeSourceContacts(),
                chapterSaved = { _, _, _ -> },
            )
        }
    }
}
