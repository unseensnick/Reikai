package reikai.translate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Before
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
 * takes the new data beside the old; missing from the first listing, or from
 * one of its two queries, as a failing provider answers, it is left whole rather than replaced by the new data alone;
 * the units are merged once more by a fresh listing, a finished mark waits for the next run.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class TranslationFolderListedFileTest(
    private val kind: Kind,
    private val hiddenFrom: Set<Int>,
    private val held: String,
) {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun setUp() = FakeSafProvider.install(context, tmp.root)

    private fun folder(): TranslationFolder {
        val root = FakeSafProvider.picked(context, tmp.root.resolve("translations").apply { mkdirs() })
        val storage = mockk<StorageManager> { every { getTranslationsDirectory() } returns root }
        return TranslationFolder(context, storage)
    }

    @Test
    fun `a second write keeps what the file held`() = runTest {
        writeWhileHidden(folder())

        kind.read(folder()) shouldBe held
    }

    // The listing that left the file out is not kept, or every later write of the process would be refused too
    @Test
    fun `the write after it takes what both hold`() = runTest {
        val folder = folder()
        writeWhileHidden(folder)

        kind.second(folder)

        kind.read(folder()) shouldBe kind.whole
    }

    private suspend fun writeWhileHidden(folder: TranslationFolder) {
        kind.first(folder())
        val seriesDir = tmp.root.resolve("translations/manga/2").listFiles()!!.single()
        val name = seriesDir.list()!!.single { kind.names(it) }
        var queries = 0
        FakeSafProvider.listingFault = { parent ->
            ChildListingFault.Without(name).takeIf { parent == seriesDir && queries++ in hiddenFrom }
        }

        kind.second(folder)
        FakeSafProvider.listingFault = null
    }

    enum class Kind(
        val names: (String) -> Boolean,
        val first: suspend (TranslationFolder) -> Unit,
        val second: suspend (TranslationFolder) -> Unit,
        val read: suspend (TranslationFolder) -> String,
        val whole: String,
    ) {
        UNITS(
            { it.endsWith(".en.json") },
            { it.write(CHAPTER, "en", mapOf("a" to "A")) },
            { it.write(CHAPTER, "en", mapOf("b" to "B")) },
            { it.read(CHAPTER, "en").orEmpty().keys.sorted().joinToString() },
            "a, b",
        ),
        FINISHED(
            { it.startsWith("finished.") },
            { val _ = it.finish(CHAPTER, "en", "One") },
            { val _ = it.finish(OTHER, "en", "Two") },
            { it.finished(listOf(CHAPTER, OTHER), "en").orEmpty().values.sorted().joinToString() },
            "One, Two",
        ),
    }

    companion object {
        private val CHAPTER = TranslatedChapter(EntryId.Manga(1), 10, "2", "T", "C", "/c")
        private val OTHER = TranslatedChapter(EntryId.Manga(1), 11, "2", "T", "C2", "/c2")
        private val NONE = emptySet<Int>()

        // A listing is two queries, the files and then their count
        private val LISTING = setOf(0, 1)
        private val COUNT = setOf(1)

        @JvmStatic
        @Parameters(name = "{0}, hidden from queries {1}: {2}")
        fun cases() = listOf(
            arrayOf<Any>(Kind.UNITS, NONE, "a, b"),
            arrayOf<Any>(Kind.UNITS, COUNT, "a, b"),
            arrayOf<Any>(Kind.UNITS, LISTING, "a, b"),
            arrayOf<Any>(Kind.FINISHED, NONE, "One, Two"),
            arrayOf<Any>(Kind.FINISHED, COUNT, "One"),
            arrayOf<Any>(Kind.FINISHED, LISTING, "One"),
        )
    }
}
