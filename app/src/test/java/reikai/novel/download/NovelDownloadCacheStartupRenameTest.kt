package reikai.novel.download

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadProvider
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import reikai.domain.download.DownloadIndexRules
import reikai.domain.novel.LnSourceIdentity
import reikai.domain.novel.NovelPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.resetVirtualDispatchers
import reikai.util.stubUniFileStatics
import reikai.util.testAppScope
import reikai.util.unstubUniFileStatics
import reikai.util.virtualDispatchers
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

/**
 * A source renamed while the app was closed has its folder moved at the next start, which can finish before the
 * download index first listens for renames. The index saved under the old folder must not outlive it under Manual,
 * which never rescans on its own.
 */
class NovelDownloadCacheStartupRenameTest {

    @TempDir
    lateinit var root: File

    @TempDir
    lateinit var cacheDir: File

    @BeforeEach
    fun setUp() {
        stubUniFileStatics()
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() {
        resetVirtualDispatchers()
        unstubUniFileStatics()
    }

    @Test
    fun `a folder renamed at startup before the index loads is read at its new name`() = runTest {
        val libraryPreferences = LibraryPreferences(InMemoryPreferenceStore())
        val novelPreferences = NovelPreferences(EmittingPreferenceStore()).apply {
            seenNovelSources().set(mapOf("plugin" to LnSourceIdentity(name = "New Site", lang = "en")))
            downloadFolderLabels().set(mapOf("plugin" to "plugin (Old Site)"))
        }
        val downloadPreferences = DownloadPreferences(InMemoryPreferenceStore()).apply {
            downloadIndexRenewHours.set(DownloadIndexRules.MANUAL)
        }
        val storageManager = mockk<StorageManager> {
            every { getNovelDownloadsDirectory() } returns UniFile.fromFile(root)
            every { changes } returns MutableSharedFlow()
        }
        val provider = NovelDownloadProvider(
            scope = testAppScope(),
            context = mockk(),
            storageManager = storageManager,
            downloadProvider = DownloadProvider(mockk(), mockk(), libraryPreferences),
            libraryPreferences = libraryPreferences,
            novelPreferences = novelPreferences,
            sourceTitles = mockk(relaxed = true),
        )
        val file = provider.chapterFileName("c1", "u1")
        File(root, "plugin (Old Site)/Title/$file").apply { parentFile!!.mkdirs() }.writeText("<p>1</p>")
        File(cacheDir, "novel_dl_index_v1.json")
            .writeText("""{"sources":{"plugin (Old Site)":{"Title":["$file"]}},"lastRenew":1}""")
        // The rename replays here, before the index exists.
        advanceUntilIdle()

        val indexDir = cacheDir
        val cache = NovelDownloadCache(
            scope = testAppScope(),
            context = mockk(relaxed = true) { every { cacheDir } returns indexDir },
            storageManager = storageManager,
            provider = provider,
            downloadPreferences = downloadPreferences,
        )
        advanceUntilIdle()

        cache.isChapterDownloaded("plugin", "Title", "c1", "u1") shouldBe true
    }
}
