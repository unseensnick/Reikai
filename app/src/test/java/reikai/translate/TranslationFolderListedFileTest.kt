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
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.ParameterizedRobolectricTestRunner.Parameters
import reikai.domain.entry.EntryId
import reikai.storage.FakeSafProvider
import reikai.storage.FakeSafProvider.ChildListingFault
import tachiyomi.domain.storage.service.StorageManager

/**
 * A file the storage folder's kept listing names, merged with by a second write over a picked SAF folder: found, it
 * takes the new data beside the old; missing from one lookup once listed, as a failing provider answers, it is left
 * whole rather than replaced by the new data alone.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class TranslationFolderListedFileTest(private val kind: Kind, private val vanishes: Boolean, private val held: String) {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun folder(): TranslationFolder {
        val root = FakeSafProvider.picked(context, tmp.root.resolve("translations").apply { mkdirs() })
        val storage = mockk<StorageManager> { every { getTranslationsDirectory() } returns root }
        return TranslationFolder(context, storage)
    }

    @Test
    fun `a second write keeps what the file held`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        kind.first(folder())
        val seriesDir = tmp.root.resolve("translations/manga/2").listFiles()!!.single()
        val name = seriesDir.list()!!.single { kind.names(it) }
        var queries = 0
        // Listed whole, then missing from the lookup after only, as a provider failing one query answers
        FakeSafProvider.listingFault = { parent ->
            ChildListingFault.Without(name).takeIf { vanishes && parent == seriesDir && queries++ == 1 }
        }

        kind.second(folder())
        FakeSafProvider.listingFault = null

        kind.read(folder()) shouldBe held
    }

    enum class Kind(
        val names: (String) -> Boolean,
        val first: suspend (TranslationFolder) -> Unit,
        val second: suspend (TranslationFolder) -> Unit,
        val read: suspend (TranslationFolder) -> String,
    ) {
        UNITS(
            { it.endsWith(".en.json") },
            { it.write(CHAPTER, "en", mapOf("a" to "A")) },
            { it.write(CHAPTER, "en", mapOf("b" to "B")) },
            { it.read(CHAPTER, "en").orEmpty().keys.sorted().joinToString() },
        ),
        EPOCHS(
            { it == "series.json" },
            { it.updateEpochs(CHAPTER.owner) { SeriesEpochs("old") } },
            { it.updateEpochs(CHAPTER.owner) { kept -> kept?.copy(chapters = mapOf("/c" to "new")) } },
            {
                it.keptEpochs(CHAPTER.owner)?.let { kept ->
                    listOf(kept.epoch) + kept.chapters.keys
                }.orEmpty().joinToString()
            },
        ),
        FINISHED(
            { it.startsWith("finished.") },
            { val _ = it.finish(CHAPTER, "en", "One") },
            { val _ = it.finish(OTHER, "en", "Two") },
            { it.finished(listOf(CHAPTER, OTHER), "en").values.sorted().joinToString() },
        ),
    }

    companion object {
        private val CHAPTER = TranslatedChapter(EntryId.Manga(1), 10, "2", "T", "C", "/c")
        private val OTHER = TranslatedChapter(EntryId.Manga(1), 11, "2", "T", "C2", "/c2")

        @JvmStatic
        @Parameters(name = "{0}, vanishes {1}: {2}")
        fun cases() = listOf(
            arrayOf<Any>(Kind.UNITS, false, "a, b"),
            arrayOf<Any>(Kind.UNITS, true, "a"),
            arrayOf<Any>(Kind.EPOCHS, false, "old, /c"),
            arrayOf<Any>(Kind.EPOCHS, true, "old"),
            arrayOf<Any>(Kind.FINISHED, false, "One, Two"),
            arrayOf<Any>(Kind.FINISHED, true, "One"),
        )
    }
}
