package mihon.core.migration.migrations

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.util.storage.DiskUtil
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import mihon.core.migration.MigrationContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.novel.LnSourceIdentity
import reikai.domain.novel.NovelPreferences
import reikai.domain.source.SourceTitlesRepository
import reikai.novel.download.NovelDownloadProvider
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

/** Novel source folders preview builds left on a real disk, re-homed by which source's novel rows own each title. */
class NovelDownloadFolderIdMigrationTest {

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

    private val store = EmittingPreferenceStore()
    private val libraryPreferences = LibraryPreferences(store)
    private val novelPreferences = NovelPreferences(store).apply {
        seenNovelSources().set(
            mapOf(
                "tachiyomi:1" to LnSourceIdentity(name = "Foo", lang = "en"),
                "tachiyomi:2" to LnSourceIdentity(name = "Foo", lang = "en"),
                "tachiyomi:4" to LnSourceIdentity(name = "Bar", lang = "en"),
                "tachiyomi:5" to LnSourceIdentity(name = "Qux", lang = "en"),
                "tachiyomi:6" to LnSourceIdentity(name = "Café", lang = "en"),
            ),
        )
        // A preview build recorded this one under the label it had before its source was renamed
        store.getString(Preference.appStateKey("novel_download_folder_labels"), "")
            .set("""{"tachiyomi:5":"Old Name (EN)"}""")
    }

    /**
     * Each case puts chapter `c.html` of title `A` at [from]; [owners] are the sources whose rows hold `A`, and [to]
     * the folders it is read from after. `Foo (EN)` is the label tachiyomi:1 and tachiyomi:2 shared, `Bar (EN)`
     * tachiyomi:4's alone, and `Cafc3a9 (EN)` tachiyomi:6's made with non-ASCII names disallowed.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "a shared label title goes to the source of it owning it | Foo (EN) | tachiyomi:1 | tachiyomi_1 (Foo EN)",
            "a shared label title goes to every source of it owning it | Foo (EN) | tachiyomi:1;tachiyomi:2 | " +
                "tachiyomi_1 (Foo EN);tachiyomi_2 (Foo EN)",
            "a label made with non-ASCII names disallowed goes to its source | Cafc3a9 (EN) | '' | " +
                "tachiyomi_6 (Café EN)",
            "a shared label title none of its sources own stays | Foo (EN) | tachiyomi:4 | Foo (EN)",
            "a label one source carries goes to it, rows aside | Bar (EN) | tachiyomi:1 | tachiyomi_4 (Bar EN)",
            "a recorded label goes to its source | Old Name (EN) | '' | tachiyomi_5 (Qux EN)",
            "a label no source carries stays | Baz (EN) | tachiyomi:1 | Baz (EN)",
            "a second folder for one id goes into the bare one | tachiyomi_1 (Foo EN) | tachiyomi:1 | tachiyomi_1",
            "a second folder goes to its id whatever the rows say | tachiyomi_1 (Foo EN) | tachiyomi:2 | tachiyomi_1",
        ],
    )
    fun `a folder is re-homed by its own name, and a shared label by its sources' rows`(
        case: String,
        from: String,
        owners: String,
        to: String,
    ) = runTest {
        File(root, "tachiyomi_1").takeIf { to == "tachiyomi_1" }?.mkdirs()
        File(root, "$from/A/c.html").apply { parentFile!!.mkdirs() }.writeText("text")

        rehome(UniFile.fromFile(root)!!, owners.split(';').filter { it.isNotEmpty() })

        to.split(';').filter { !File(root, "$it/A/c.html").isFile } shouldBe emptyList()
    }

    /** A source with no folder yet takes the label folder whole, by a rename, so nothing is copied or set aside. */
    @Test
    fun `a label folder its one source has no folder for is renamed, not copied`() = runTest {
        File(root, "Bar (EN)/A/c.html").apply { parentFile!!.mkdirs() }.writeText("text")

        rehome(UniFile.fromFile(root)!!, emptyList())

        root.list()!!.toList() shouldBe listOf("tachiyomi_4 (Bar EN)")
    }

    /** The id's folder already holds the title, and the chapter both hold stays its own, as a merge leaves it. */
    @Test
    fun `a second folder merges into an id folder that already holds the title`() = runTest {
        File(root, "tachiyomi_1/A/c.html").apply { parentFile!!.mkdirs() }.writeText("kept")
        File(root, "tachiyomi_1 (Foo EN)/A/c.html").apply { parentFile!!.mkdirs() }.writeText("other")
        File(root, "tachiyomi_1 (Foo EN)/A/d.html").writeText("moved")

        rehome(UniFile.fromFile(root)!!, emptyList())

        (File(root, "tachiyomi_1/A/c.html").readText() to File(root, "tachiyomi_1/A/d.html").readText()) shouldBe
            ("kept" to "moved")
    }

    /** A bare 0.5.1 folder of a source the seen record lacks is that source's by its novel rows, so it stays home. */
    @Test
    fun `a folder of a source known only by its novel rows is not taken for another source`() = runTest {
        File(root, "tachiyomi_3/A/c.html").apply { parentFile!!.mkdirs() }.writeText("text")

        rehome(UniFile.fromFile(root)!!, listOf("tachiyomi:1"), mapOf("tachiyomi:3" to listOf("B")))

        File(root, "tachiyomi_3/A/c.html").isFile shouldBe true
    }

    /** A title the free-space floor holds back stays where it is, logged, so no launch repeats the run. */
    @Test
    fun `a run on a readable root clears the owed mark, a title left behind included`() = runTest {
        File(root, "Foo (EN)/A/c.html").apply { parentFile!!.mkdirs() }.writeText("text")
        every { DiskUtil.getAvailableStorageSpace(any<UniFile>()) } returns 0L

        rehome(UniFile.fromFile(root)!!, listOf("tachiyomi:1"))

        (novelPreferences.novelDownloadRehomeOwed().get() to File(root, "Foo (EN)/A/c.html").isFile) shouldBe
            (false to true)
    }

    @Test
    fun `a root that cannot be listed stays owed`() = runTest {
        rehome(mockk { every { listFiles() } returns null }, emptyList())

        novelPreferences.novelDownloadRehomeOwed().get() shouldBe true
    }

    @Test
    fun `a label folder that cannot be listed stays owed`() = runTest {
        val unreadable = mockk<UniFile>(relaxed = true) {
            every { name } returns "Bar (EN)"
            every { isDirectory } returns true
            every { listFiles() } returns null
        }

        rehome(mockk(relaxed = true) { every { listFiles() } returns arrayOf(unreadable) }, emptyList())

        novelPreferences.novelDownloadRehomeOwed().get() shouldBe true
    }

    /** The provider reads the root again to find the owner's folder, and that listing fails. */
    @Test
    fun `a title whose new folder cannot be found or made stays owed`() = runTest {
        val title = mockk<UniFile>(relaxed = true) {
            every { name } returns "A"
            every { isDirectory } returns true
            every { listFiles() } returns emptyArray()
        }
        val shared = mockk<UniFile>(relaxed = true) {
            every { name } returns "Foo (EN)"
            every { isDirectory } returns true
            every { listFiles() } returns arrayOf(title)
        }

        rehome(
            mockk(relaxed = true) { every { listFiles() } returnsMany listOf(arrayOf(shared), null) },
            listOf("tachiyomi:1"),
        )

        novelPreferences.novelDownloadRehomeOwed().get() shouldBe true
    }

    private suspend fun rehome(
        downloads: UniFile,
        owners: List<String>,
        otherRows: Map<String, List<String>> = emptyMap(),
    ) {
        val storageManager = mockk<StorageManager> { every { getNovelDownloadsDirectory() } returns downloads }
        val sourceTitles = mockk<SourceTitlesRepository> {
            coEvery { novelTitlesBySource() } returns owners.associateWith { listOf("A") } + otherRows
        }
        val migration = NovelDownloadFolderIdMigration(
            context = mockk(relaxed = true),
            preferenceStore = store,
            novelPreferences = novelPreferences,
            storageManager = storageManager,
            provider = NovelDownloadProvider(
                context = mockk(relaxed = true),
                storageManager = storageManager,
                downloadProvider = DownloadProvider(mockk(), mockk(), libraryPreferences),
                libraryPreferences = libraryPreferences,
                novelPreferences = novelPreferences,
            ),
            cache = mockk(relaxed = true),
            sourceTitles = sourceTitles,
        )
        migration(MigrationContext(dryrun = false, previousVersion = 212))
        migration.resumeRehome()
    }
}
