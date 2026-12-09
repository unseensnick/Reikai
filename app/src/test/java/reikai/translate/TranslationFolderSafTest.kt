package reikai.translate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.entry.EntryId
import reikai.novel.download.NovelDownloadProvider
import reikai.storage.FakeSafProvider
import reikai.storage.FakeSafProvider.ChildListingFault
import tachiyomi.domain.storage.service.StorageManager

/** The storage folder over a picked SAF folder, whose provider can answer a listing it has not finished loading. */
@RunWith(RobolectricTestRunner::class)
class TranslationFolderSafTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val chapter = TranslatedChapter(EntryId.Manga(1), 10, "2", "T", "C", "/c")

    private fun folder(): TranslationFolder {
        val root = FakeSafProvider.picked(context, tmp.root.resolve("translations").apply { mkdirs() })
        val storage = mockk<StorageManager> { every { getTranslationsDirectory() } returns root }
        val provider = mockk<NovelDownloadProvider> {
            every { novelDirName(any<String>()) } returns "T"
            every { chapterFileName(any(), any(), any()) } returns "C.html"
        }
        return TranslationFolder(context, storage, provider)
    }

    @Test
    fun `a write after a listing that was still loading keeps the units already in the file`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        folder().write(chapter, "en", mapOf("a" to "A"))
        // The folder holding the chapter's file answers its first listing (files, then their count) as still loading
        var loading = 2
        FakeSafProvider.listingFault = { parent ->
            ChildListingFault.Loading.takeIf {
                loading > 0 && parent.listFiles().orEmpty().any { it.name.endsWith(".json") }
            }?.also { loading-- }
        }

        folder().write(chapter, "en", mapOf("b" to "B"))

        folder().read(chapter, "en")["a"] shouldBe "A"
    }
}
