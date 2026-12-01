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
            ),
        )
    }

    /** Each case puts chapter `c.html` of title `A` at [from]; [owners] are the sources whose rows hold `A`. */
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "one owner takes the title | Foo (EN) | tachiyomi:1 | tachiyomi_1 (Foo EN)",
            "two owners leave it | Foo (EN) | tachiyomi:1;tachiyomi:2 | Foo (EN)",
            "no owner leaves it | Foo (EN) | '' | Foo (EN)",
            "a second folder for one id goes into the bare one | tachiyomi_1 (Foo EN) | tachiyomi:1 | tachiyomi_1",
        ],
    )
    fun `a title is re-homed only into the one source that owns it`(
        case: String,
        from: String,
        owners: String,
        to: String,
    ) = runTest {
        File(root, "tachiyomi_1").takeIf { to == "tachiyomi_1" }?.mkdirs()
        File(root, "$from/A/c.html").apply { parentFile!!.mkdirs() }.writeText("text")

        rehome(UniFile.fromFile(root)!!, owners.split(';').filter { it.isNotEmpty() })

        File(root, "$to/A/c.html").isFile shouldBe true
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
