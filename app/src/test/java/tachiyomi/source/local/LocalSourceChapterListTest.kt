package tachiyomi.source.local

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.SManga
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.io.LocalSourceFileSystem
import java.io.File

/** What a local manga's chapter list reads off its folder, since an empty list deletes every chapter row. */
@RunWith(RobolectricTestRunner::class)
class LocalSourceChapterListTest {

    private val context = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val root = File(context.cacheDir, "local-manga").apply {
        deleteRecursively()
        mkdirs()
    }
    private val fileSystem = LocalSourceFileSystem(
        mockk<StorageManager> { every { getLocalSourceDirectory() } returns UniFile.fromFile(root) },
    )
    private val source = LocalSource(context, fileSystem, mockk(relaxed = true))

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private suspend fun chapterUrls(series: String) = source.getMangaUpdate(
        SManga.create().apply {
            url = series
            title = series
        },
        emptyList(),
        fetchDetails = false,
        fetchChapters = true,
    ).chapters.map { it.url }

    @Test
    fun `a series folder that is not there fails the refresh instead of listing nothing`() = runTest {
        runCatching { chapterUrls("Gone") }.isFailure shouldBe true
    }

    @Test
    fun `a series folder that lists no chapter file fails the refresh`() = runTest {
        File(root, "Empty").mkdirs()

        runCatching { chapterUrls("Empty") }.isFailure shouldBe true
    }

    @Test
    fun `a series folder's chapters are listed`() = runTest {
        File(root, "Saga/Ch 1").mkdirs()

        chapterUrls("Saga") shouldBe listOf("Saga/Ch 1")
    }

    @Test
    fun `a series folder on picked storage that cannot be listed whole fails the refresh`() = runTest {
        File(root, "Saga/Ch 1").mkdirs()
        // No provider answers this picked folder's count, so its listing cannot be told whole.
        val picked = spyk(UniFile.fromFile(File(root, "Saga"))!!) {
            every { uri } returns Uri.parse(
                "content://com.android.externalstorage.documents/tree/primary%3AManga/document/primary%3AManga%2FSaga",
            )
        }
        val pickedRoot = spyk(UniFile.fromFile(root)!!) { every { findFile("Saga") } returns picked }
        val source = LocalSource(
            context,
            LocalSourceFileSystem(mockk<StorageManager> { every { getLocalSourceDirectory() } returns pickedRoot }),
            mockk(relaxed = true),
        )
        val saga = SManga.create().apply {
            url = "Saga"
            title = "Saga"
        }

        runCatching { source.getMangaUpdate(saga, emptyList(), fetchDetails = false, fetchChapters = true) }
            .isFailure shouldBe true
    }
}
