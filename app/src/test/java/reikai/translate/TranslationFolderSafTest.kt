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
        return TranslationFolder(context, storage)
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

    @Test
    fun `a series' epochs whose folder is still loading read as unreadable and are not written over`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val kept = SeriesEpochs("series", mapOf("/c" to "chapter"))
        folder().updateEpochs(chapter.owner) { kept }
        var loading = 2
        FakeSafProvider.listingFault = { parent ->
            ChildListingFault.Loading.takeIf {
                loading > 0 && parent.listFiles().orEmpty().any { it.name == "series.json" }
            }?.also { loading-- }
        }
        var seen: SeriesEpochs? = SeriesEpochs()

        folder().updateEpochs(chapter.owner) {
            seen = it
            SeriesEpochs("other")
        }

        (seen to folder().keptEpochs(chapter.owner)) shouldBe (null to kept)
    }

    @Test
    fun `a series' epochs the folder refused are not reported written`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        folder().updateEpochs(chapter.owner) { SeriesEpochs("old") }
        FakeSafProvider.onCall = { call, target ->
            if (call in WRITES && target.name.startsWith("series.json")) error("write refused")
        }
        var written = false

        folder().updateEpochs(chapter.owner, written = { written = true }) { SeriesEpochs("new") }

        written shouldBe false
    }

    private companion object {
        val WRITES = setOf("createDocument", "renameDocument")
    }

    @Test
    fun `deleting many of a series' chapters lists its folder no more often than deleting one`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val folder = folder()
        val storage = TranslationStorage(mockk(), folder)
        val one = listOf(TranslatedChapter(EntryId.Manga(1), 10, "2", "A", "C", "/a/1"))
        val three = (1..3).map { TranslatedChapter(EntryId.Manga(1), 20L + it, "2", "B", "C$it", "/b/$it") }
        (one + three).forEach {
            folder.write(it, "en", mapOf("u" to "U"))
            folder.finish(it, "en", null)
        }
        var listings = 0
        FakeSafProvider.listingFault = {
            listings++
            null
        }

        storage.delete(one)
        val forOne = listings
        storage.delete(three)

        listings - forOne shouldBe forOne
    }
}
