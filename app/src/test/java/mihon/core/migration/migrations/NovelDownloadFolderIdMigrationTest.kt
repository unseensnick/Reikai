package mihon.core.migration.migrations

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadProvider
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import mihon.core.migration.MigrationContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.novel.LnSourceIdentity
import reikai.domain.novel.NovelPreferences
import reikai.novel.download.NovelDownloadProvider
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

/** Novel source folders a preview build named by label, on a real disk, and the labels it recorded for them. */
class NovelDownloadFolderIdMigrationTest {

    @TempDir
    lateinit var root: File

    @BeforeEach
    fun stubStatics() = stubUniFileStatics()

    @AfterEach
    fun restoreStatics() = unstubUniFileStatics()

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

    /** Labels as `source=label` pairs split by `;`, each label's folder holding one title. */
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "a label one source used takes its id first | tachiyomi:1=Foo (EN) | tachiyomi_1 (Foo EN)",
            "a plugin's id-first folder stays | plugin=plugin (Old) | plugin (Old)",
            "a label two sources shared stays | tachiyomi:1=Foo (EN);tachiyomi:2=Foo (EN) | Foo (EN)",
        ],
    )
    fun `a recorded label folder is renamed only when one source used it`(
        case: String,
        recorded: String,
        expected: String,
    ) = runTest {
        val labels = recorded.split(';').associate { it.substringBefore('=') to it.substringAfter('=') }
        labels.values.forEach { File(root, "$it/Title").mkdirs() }
        store.getString(Preference.appStateKey("novel_download_folder_labels"), "")
            .set(labels.entries.joinToString(",", "{", "}") { (source, label) -> "\"$source\":\"$label\"" })

        migration()(MigrationContext(dryrun = false, previousVersion = 212))

        root.list()!!.toList() shouldBe listOf(expected)
    }

    private fun migration(): NovelDownloadFolderIdMigration {
        val storageManager = mockk<StorageManager> {
            every { getNovelDownloadsDirectory() } returns UniFile.fromFile(root)
        }
        return NovelDownloadFolderIdMigration(
            context = mockk(relaxed = true),
            preferenceStore = store,
            storageManager = storageManager,
            provider = NovelDownloadProvider(
                context = mockk(relaxed = true),
                storageManager = storageManager,
                downloadProvider = DownloadProvider(mockk(), mockk(), libraryPreferences),
                libraryPreferences = libraryPreferences,
                novelPreferences = novelPreferences,
            ),
            cache = mockk(relaxed = true),
        )
    }
}
