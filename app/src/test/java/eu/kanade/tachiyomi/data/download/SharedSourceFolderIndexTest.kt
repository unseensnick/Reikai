package eu.kanade.tachiyomi.data.download

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.online.HttpSource
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.download.DownloadIndexRules
import reikai.domain.download.UnsavedIndexMark
import reikai.util.resetVirtualDispatchers
import reikai.util.testAppScope
import reikai.util.virtualDispatchers
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import kotlin.time.Duration.Companion.seconds

/**
 * Two source ids of one name share one download folder. A change through either id counts for the other, before a
 * restart and after the saved index is read back under Manual, which never rescans.
 * Under Robolectric for a real AtomicFile and Uri, since the index is saved and keyed by folder uri.
 */
@RunWith(RobolectricTestRunner::class)
class SharedSourceFolderIndexTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val preferences = InMemoryPreferenceStore()
    private val older = source(1L)
    private val newer = source(2L)
    private val throughOlder = Manga.create().copy(id = 1L, source = 1L, title = "Series")
    private val throughNewer = Manga.create().copy(id = 2L, source = 2L, title = "Series")
    private val savedIndex get() = File(context.cacheDir, "dl_index_cache_v3")
    private val unsavedMark get() = File(context.cacheDir, "dl_index_unsaved")
    private lateinit var root: File

    @Before
    fun setUp() {
        virtualDispatchers()
        savedIndex.delete()
        unsavedMark.delete()
        root = tmp.newFolder("downloads")
        File(root, "src/Series/Chapter 1").mkdirs()
        DownloadPreferences(preferences).downloadIndexRenewHours.set(DownloadIndexRules.MANUAL)
    }

    @After
    fun tearDown() = resetVirtualDispatchers()

    private fun source(id: Long) = mockk<HttpSource> {
        every { this@mockk.id } returns id
        every { this@mockk.toString() } returns "src"
    }

    /** An index over [installed], read back from the saved copy if there is one, else scanned. */
    private fun TestScope.cache(
        installed: List<HttpSource>,
        loading: CompletableDeferred<Unit> = CompletableDeferred(Unit),
    ): DownloadCache {
        val storage = mockk<StorageManager> {
            every { changes } returns MutableSharedFlow()
            every { getDownloadsDirectory() } returns UniFile.fromFile(root)
        }
        val cache = DownloadCache(
            fileGuard = reikai.domain.download.openDownloadGuard(),
            scope = testAppScope(),
            context = context,
            provider = DownloadProvider(context, storage, LibraryPreferences(preferences)),
            sourceManager = mockk {
                coEvery { getOnlineSources() } coAnswers {
                    loading.await()
                    installed
                }
                coEvery { getStubSources() } returns emptyList()
                coEvery { get(any<Long>()) } answers { listOf(older, newer).find { it.id == firstArg<Long>() } }
            },
            storageManager = storage,
            downloadPreferences = DownloadPreferences(preferences),
        )
        // The saved index loads first: a query before it would find no scan time and rescan, linking every id anyway.
        runCurrent()
        val _ = cache.getDownloadCount(throughOlder)
        if (loading.isCompleted) advanceUntilIdle() else runCurrent()
        return cache
    }

    /**
     * Lets the pending save land. The old copy goes first because Robolectric's AtomicFile renames its new copy over
     * the old one, which a Windows host refuses, keeping the old; a device replaces it. The check rules out a restart
     * that passes only because a missing index was rescanned.
     */
    private fun TestScope.saved() {
        savedIndex.delete()
        advanceUntilIdle()
        savedIndex.exists() shouldBe true
    }

    private suspend fun TestScope.downloadThroughNewer(cache: DownloadCache, chapter: String) {
        File(root, "src/Series/$chapter").mkdirs()
        cache.addChapter(chapter, UniFile.fromFile(File(root, "src/Series"))!!, throughNewer)
        saved()
    }

    @Test
    fun `a chapter downloaded through the newer id counts for the older one`() = runTest {
        val cache = cache(installed = listOf(older))

        downloadThroughNewer(cache, "Chapter 2")

        cache.getDownloadCount(throughOlder) shouldBe 2
    }

    /**
     * Killed before a download was saved, then again while the next start still waited for its extensions: a save in
     * between must not pass the old index off as read again, since under Manual nothing else would ever look.
     */
    @Test
    fun `a change lost to a kill is found even when the next start is killed before its scan`() = runTest {
        val _ = cache(installed = listOf(older))
        File(root, "src/Series/Chapter 2").mkdirs()
        val _ = UnsavedIndexMark(unsavedMark).changed()
        val _ = cache(installed = listOf(older), loading = CompletableDeferred())
        // The save waits a second, the scan up to thirty for the extensions
        savedIndex.delete()
        advanceTimeBy(5.seconds)
        savedIndex.exists() shouldBe true

        cache(installed = listOf(older)).getDownloadCount(throughOlder) shouldBe 2
    }

    /** Fails if the saved index is read back without its ids linked. */
    @Test
    fun `after a restart a chapter downloaded through either id counts for both`() = runTest {
        downloadThroughNewer(cache(installed = listOf(older)), "Chapter 2")
        val restarted = cache(installed = listOf(older, newer))

        downloadThroughNewer(restarted, "Chapter 3")

        restarted.getDownloadCount(throughOlder) shouldBe 3
    }

    /**
     * A saved index written before the ids were linked, each id holding its own copy of the folder. Two saves made
     * by the cache's own path are joined, since protobuf reads two messages back to back as one with both maps'
     * entries. Read back under Manual, the copies disagree, so the index rescans rather than trust either.
     */
    @Test
    fun `a saved index whose copies of one folder disagree is rescanned`() = runTest {
        val _ = cache(installed = listOf(older))
        val olderOnly = savedIndex.readBytes()
        savedIndex.delete()
        downloadThroughNewer(cache(installed = listOf(newer)), "Chapter 2")
        savedIndex.writeBytes(olderOnly + savedIndex.readBytes())

        cache(installed = listOf(older, newer)).getDownloadCount(throughOlder) shouldBe 2
    }

    /** One entry per id after the load would leave the deleted chapter counted for the newer id. */
    @Test
    fun `after a restart a chapter deleted through one id is gone for both and stays gone`() = runTest {
        downloadThroughNewer(cache(installed = listOf(older)), "Chapter 2")
        val restarted = cache(installed = listOf(older, newer))

        File(root, "src/Series/Chapter 2").delete()
        restarted.removeChapter(Chapter.create().copy(name = "Chapter 2", url = "/2"), throughOlder)
        saved()
        val counts = listOf(restarted, cache(installed = listOf(older, newer))).map {
            it.getDownloadCount(throughNewer)
        }

        counts shouldBe listOf(1, 1)
    }
}
