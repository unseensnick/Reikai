package mihon.core.migration.migrations

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.util.storage.DiskUtil
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import mihon.core.migration.MigrationContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import reikai.domain.novel.LnSourceIdentity
import reikai.domain.novel.NovelPreferences
import reikai.novel.download.NovelDownloadProvider
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.stubUniFileStatics
import reikai.util.testAppScope
import reikai.util.unstubUniFileStatics
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

/**
 * Bare-id novel source folders on a real disk. Two app catalogues of one name and language (an extension's
 * version id bump) label to one folder, as manga's share one, so the second one's downloads have to reach it.
 */
class NovelDownloadSourceFolderMigrationTest {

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
                "tachiyomi:1" to LnSourceIdentity(name = "Foo", lang = "en"),
                "tachiyomi:2" to LnSourceIdentity(name = "Foo", lang = "en"),
            ),
        )
    }

    private val migration by lazy { migration(UniFile.fromFile(root)) }

    private fun migration(downloads: UniFile?, scope: CoroutineScope = testAppScope()) =
        NovelDownloadSourceFolderMigration(novelPreferences, provider(downloads, scope), cache = mockk(relaxed = true))

    private fun provider(downloads: UniFile?, scope: CoroutineScope) =
        NovelDownloadProvider(
            scope = scope,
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

    /** The free-space floor stops the merge; the label is recorded only once a later launch has finished it. */
    @Test
    fun `a merge the upgrade left at the free-space floor finishes on the next launch`() = runTest {
        File(root, "tachiyomi_1/A").mkdirs()
        File(root, "tachiyomi_2/B").mkdirs()
        File(root, "tachiyomi_2/B/Ch 1.html").writeText("<p>text</p>")
        mockkObject(DiskUtil)
        every { DiskUtil.getAvailableStorageSpace(any<UniFile>()) } returns 0L
        val upgrade = CoroutineScope(StandardTestDispatcher(testScheduler))
        migration(UniFile.fromFile(root), upgrade)(MigrationContext(dryrun = false, previousVersion = 206))
        advanceUntilIdle()
        upgrade.cancel()
        val afterUpgrade = novelPreferences.downloadFolderLabels().get()["tachiyomi:2"]

        every { DiskUtil.getAvailableStorageSpace(any<UniFile>()) } returns Long.MAX_VALUE
        provider(UniFile.fromFile(root), CoroutineScope(StandardTestDispatcher(testScheduler)))
        advanceUntilIdle()
        unmockkObject(DiskUtil)

        listOf(
            afterUpgrade,
            File(root, "Foo (EN)/B/Ch 1.html").isFile,
            novelPreferences.downloadFolderLabels().get()["tachiyomi:2"],
        ) shouldBe
            listOf("tachiyomi:2", true, "Foo (EN)")
    }

    /** The migration never runs again, so a folder it could not read is left to the rename every launch runs. */
    @Test
    fun `a source whose folder cannot be read is recorded at its bare id`() = runTest {
        migration(mockk { every { listFiles() } returns null })(MigrationContext(dryrun = false, previousVersion = 206))

        novelPreferences.downloadFolderLabels().get() shouldBe
            mapOf("tachiyomi:1" to "tachiyomi:1", "tachiyomi:2" to "tachiyomi:2")
    }

    @Test
    fun `a second catalogue labelled onto a taken folder has its downloads moved into it`() = runTest {
        File(root, "tachiyomi_1/A").mkdirs()
        File(root, "tachiyomi_2/B").mkdirs()
        File(root, "tachiyomi_2/B/Ch 1.html").writeText("<p>text</p>")

        migration(MigrationContext(dryrun = false, previousVersion = 206))

        File(root, "Foo (EN)/B/Ch 1.html").readText() shouldBe "<p>text</p>"
    }

    @Test
    fun `a title both catalogues hold gets the chapters it lacks`() = runTest {
        File(root, "tachiyomi_1/A").mkdirs()
        File(root, "tachiyomi_1/A/Ch 1.html").writeText("<p>one</p>")
        File(root, "tachiyomi_2/A").mkdirs()
        File(root, "tachiyomi_2/A/Ch 2.html").writeText("<p>two</p>")

        migration(MigrationContext(dryrun = false, previousVersion = 206))

        File(root, "Foo (EN)/A/Ch 2.html").readText() shouldBe "<p>two</p>"
    }
}
