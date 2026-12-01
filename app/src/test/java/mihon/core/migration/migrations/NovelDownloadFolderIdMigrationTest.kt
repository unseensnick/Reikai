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

/** Novel source folders preview builds left on a real disk, re-homed only where their own name is unambiguous. */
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
                "ReLib" to LnSourceIdentity(name = "ReLib Site"),
                "tachiyomi:7" to LnSourceIdentity(name = "ReLib", lang = ""),
            ),
        )
        // A preview build recorded this one under the label it had before its source was renamed
        store.getString(Preference.appStateKey("novel_download_folder_labels"), "")
            .set("""{"tachiyomi:5":"Old Name (EN)"}""")
    }

    /**
     * Each case puts chapter `c.html` of title `A` at [from], read from [to] after. `Foo (EN)` is the label
     * tachiyomi:1 and tachiyomi:2 shared, `Bar (EN)` tachiyomi:4's alone, `Cafc3a9 (EN)` tachiyomi:6's made with
     * non-ASCII names disallowed, and `ReLib` both a plugin's id and a catalogue's label with no language.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "a label one source carries goes to it | Bar (EN) | tachiyomi_4 (Bar EN)",
            "a recorded label goes to its source | Old Name (EN) | tachiyomi_5 (Qux EN)",
            "a label made with non-ASCII disallowed goes to its source | Cafc3a9 (EN) | tachiyomi_6 (Café EN)",
            "a shared label stays | Foo (EN) | Foo (EN)",
            "a label no source carries stays | Baz (EN) | Baz (EN)",
            "a name a plugin id and a catalogue label share stays | ReLib | ReLib",
            "a second folder for one id goes into the bare one | tachiyomi_1 (Foo EN) | tachiyomi_1",
        ],
    )
    fun `a folder is re-homed only where its own name names one source`(case: String, from: String, to: String) =
        runTest {
            File(root, "tachiyomi_1").takeIf { to == "tachiyomi_1" }?.mkdirs()
            File(root, "$from/A/c.html").apply { parentFile!!.mkdirs() }.writeText("text")

            rehome(UniFile.fromFile(root)!!)

            File(root, "$to/A/c.html").isFile shouldBe true
        }

    /** A source with no folder yet takes the label folder whole, by a rename, so nothing is copied or set aside. */
    @Test
    fun `a label folder its one source has no folder for is renamed, not copied`() = runTest {
        File(root, "Bar (EN)/A/c.html").apply { parentFile!!.mkdirs() }.writeText("text")

        rehome(UniFile.fromFile(root)!!)

        root.list()!!.toList() shouldBe listOf("tachiyomi_4 (Bar EN)")
    }

    /** An unseen source's label is unknown, so it could be the one naming the folder: labels wait for it. */
    @Test
    fun `a label stays while a source with novel rows is unseen, and the run settles`() = runTest {
        File(root, "Bar (EN)/A/c.html").apply { parentFile!!.mkdirs() }.writeText("text")

        rehome(UniFile.fromFile(root)!!, rowSources = setOf("tachiyomi:4", "tachiyomi:9"))

        (File(root, "Bar (EN)/A/c.html").isFile to novelPreferences.novelDownloadRehomeMarks().get()) shouldBe
            (true to 0)
    }

    /** The id's folder already holds the title, and the chapter both hold stays its own, as a merge leaves it. */
    @Test
    fun `a second folder merges into an id folder that already holds the title`() = runTest {
        File(root, "tachiyomi_1/A/c.html").apply { parentFile!!.mkdirs() }.writeText("kept")
        File(root, "tachiyomi_1 (Foo EN)/A/c.html").apply { parentFile!!.mkdirs() }.writeText("other")
        File(root, "tachiyomi_1 (Foo EN)/A/d.html").writeText("moved")

        rehome(UniFile.fromFile(root)!!)

        (File(root, "tachiyomi_1/A/c.html").readText() to File(root, "tachiyomi_1/A/d.html").readText()) shouldBe
            ("kept" to "moved")
    }

    /** A title the free-space floor holds back stays where it is, logged, so no launch repeats the run. */
    @Test
    fun `a run on a readable root settles, a title left behind included`() = runTest {
        File(root, "tachiyomi_1/A").mkdirs()
        File(root, "tachiyomi_1 (Foo EN)/A/c.html").apply { parentFile!!.mkdirs() }.writeText("text")
        every { DiskUtil.getAvailableStorageSpace(any<UniFile>()) } returns 0L

        rehome(UniFile.fromFile(root)!!)

        val left = File(root, "tachiyomi_1 (Foo EN)/A/c.html")
        (novelPreferences.novelDownloadRehomeMarks().get() to left.isFile) shouldBe (0 to true)
    }

    /** A source seen, or a restore, during the run owes a run of its own, which the finishing one must not settle. */
    @Test
    fun `a mark made during a run outlives it`() = runTest {
        File(root, "Bar (EN)/A/c.html").apply { parentFile!!.mkdirs() }.writeText("text")

        rehome(UniFile.fromFile(root)!!, markDuringRun = true)

        novelPreferences.novelDownloadRehomeMarks().get() shouldBe 2
    }

    @Test
    fun `a root that cannot be listed stays owed`() = runTest {
        rehome(mockk { every { listFiles() } returns null })

        novelPreferences.novelDownloadRehomeMarks().get() shouldBe 1
    }

    @Test
    fun `a label folder that cannot be listed stays owed`() = runTest {
        val unreadable = mockk<UniFile>(relaxed = true) {
            every { name } returns "Bar (EN)"
            every { isDirectory } returns true
            every { listFiles() } returns null
        }

        rehome(mockk(relaxed = true) { every { listFiles() } returns arrayOf(unreadable) })

        novelPreferences.novelDownloadRehomeMarks().get() shouldBe 1
    }

    /** A folder the provider cannot make would fail the same way every launch, so the title is left, logged. */
    @Test
    fun `a title whose new folder cannot be made is left and the run settles`() = runTest {
        val title = mockk<UniFile>(relaxed = true) {
            every { name } returns "A"
            every { isDirectory } returns true
            every { listFiles() } returns emptyArray()
        }
        val label = mockk<UniFile>(relaxed = true) {
            every { name } returns "Bar (EN)"
            every { isDirectory } returns true
            every { listFiles() } returns arrayOf(title)
        }

        rehome(mockk(relaxed = true) { every { listFiles() } returnsMany listOf(arrayOf(label), null) })

        novelPreferences.novelDownloadRehomeMarks().get() shouldBe 0
    }

    private suspend fun rehome(
        downloads: UniFile,
        rowSources: Set<String> = novelPreferences.seenNovelSources().get().keys,
        markDuringRun: Boolean = false,
    ) {
        val storageManager = mockk<StorageManager> { every { getNovelDownloadsDirectory() } returns downloads }
        val sourceTitles = mockk<SourceTitlesRepository> {
            coEvery { novelSources() } answers {
                if (markDuringRun) novelPreferences.markDownloadRehomeOwed()
                rowSources
            }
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
