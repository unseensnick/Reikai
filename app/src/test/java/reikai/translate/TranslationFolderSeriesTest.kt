package reikai.translate

import android.media.MediaScannerConnection
import com.hippo.unifile.UniFile
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.entry.EntryId
import reikai.domain.translate.TranslationCacheRepository
import reikai.domain.translate.TranslationFilesStub
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

/** Translations on a real disk, where a novel and a manga can share a source id string and an address. */
class TranslationFolderSeriesTest {

    @TempDir
    lateinit var root: File

    @BeforeEach
    fun stubStatics() {
        stubUniFileStatics()
        mockkStatic(MediaScannerConnection::class)
        every { MediaScannerConnection.scanFile(any(), any(), any(), any()) } just Runs
    }

    @AfterEach
    fun restoreStatics() {
        unstubUniFileStatics()
        unmockkStatic(MediaScannerConnection::class)
    }

    private val folder by lazy { newFolder() }

    // A fresh one reads only what is on disk
    private fun newFolder(): TranslationFolder {
        val storage = mockk<StorageManager> {
            every { getTranslationsDirectory() } returns UniFile.fromFile(root)
            every { changes } returns MutableSharedFlow()
        }
        return TranslationFolder(context = mockk(), storageManager = storage)
    }

    private fun chapter(series: EntryId) = TranslatedChapter(series, 7L, "1234", "/series", "Chapter 1", "/c/1")

    @Test
    fun `a series counts as kept once the folder holds anything of it, unknown with no folder`() = runTest {
        val manga = chapter(EntryId.Manga(1L))
        folder.keepsSeries(manga.owner) shouldBe KeptSeries.NOTHING

        folder.write(manga, "en", mapOf("a" to "manga"))
        val withFiles = folder.keepsSeries(manga.owner)
        folder.updateEpochs(manga.owner) { SeriesEpochs("renewed") }

        withFiles shouldBe KeptSeries.NO_EPOCHS
        folder.keepsSeries(manga.owner) shouldBe KeptSeries.EPOCHS
        folder.keepsSeries(chapter(EntryId.Novel(1L)).owner) shouldBe KeptSeries.NOTHING
        val noFolder = mockk<StorageManager> {
            every { getTranslationsDirectory() } returns null
            every { changes } returns MutableSharedFlow()
        }
        TranslationFolder(context = mockk(), storageManager = noFolder).keepsSeries(manga.owner) shouldBe
            KeptSeries.UNKNOWN
    }

    @Test
    fun `a manga's translations are kept apart from a novel's of the same source and title`() = runTest {
        val novel = chapter(EntryId.Novel(1L))
        val manga = chapter(EntryId.Manga(1L))

        folder.write(novel, "en", mapOf("a" to "novel"))
        folder.write(manga, "en", mapOf("a" to "manga"))

        folder.read(novel, "en") shouldBe mapOf("a" to "novel")
        folder.read(manga, "en") shouldBe mapOf("a" to "manga")
        File(root, "manga/1234").listFiles().orEmpty().single().listFiles().orEmpty().size shouldBe 1
    }

    @Test
    fun `a page processed again takes its earlier file's place, and its chapter's delete takes them all`() =
        runTest {
            val manga = chapter(EntryId.Manga(1L))
            val _ = folder.writePage(manga, "en", 3, "old", byteArrayOf(1)) { true }
            val _ = folder.writePage(manga, "en", 3, "new", byteArrayOf(2)) { true }
            val _ = folder.writePage(manga, "en", 4, "new", byteArrayOf(4)) { true }

            val kept = listOf(folder.readPage(manga, "en", 3, "old"), folder.readPage(manga, "en", 3, "new"))
            folder.delete(listOf(manga))

            kept.map { (it as? KeptPage.Bytes)?.bytes?.toList() } shouldBe listOf(null, listOf<Byte>(2))
            folder.readPage(manga, "en", 4, "new") shouldBe KeptPage.None
        }

    @Test
    fun `a page from a plan begun before the latest keeps nothing, and the newer page stays`() =
        runTest {
            val manga = chapter(EntryId.Manga(1L))
            val storage = TranslationStorage(NoCache, folder)
            val older = storage.planStamp()
            val late = storage.session()
            storage.planPages(manga, "en", "new", storage.planStamp())
            // The older plan records last, as one that waited longer on the settings would
            storage.planPages(manga, "en", "old", older)
            val _ = storage.session().writePage(manga, "en", 3, "k-new", "new", byteArrayOf(2))

            val _ = late.writePage(manga, "en", 3, "k-old", "old", byteArrayOf(1))

            listOf(folder.readPage(manga, "en", 3, "k-new"), folder.readPage(manga, "en", 3, "k-old"))
                .map { (it as? KeptPage.Bytes)?.bytes?.toList() } shouldBe listOf(listOf<Byte>(2), null)
        }

    @Test
    fun `a page from a run begun before Clear translations is not kept`() = runTest {
        val manga = chapter(EntryId.Manga(1L))
        val storage = TranslationStorage(NoCache, folder)
        val before = storage.session()
        val _ = storage.clear()

        val _ = before.writePage(manga, "en", 3, "k", "d", byteArrayOf(1))

        folder.readPage(manga, "en", 3, "k") shouldBe KeptPage.None
    }

    // The one file of the kind on disk, as the folder hashes its names
    private fun onDisk(suffix: String) = root.walk().single { it.name.endsWith(suffix) }

    @Test
    fun `a page the folder cannot take is not stored`() = runTest {
        val manga = chapter(EntryId.Manga(1L))
        folder.write(manga, "en", mapOf("a" to "A"))
        val units = onDisk(".en.json")
        File(units.parentFile, units.name.replace(".json", ".pages")).writeText("a file where the folder goes")

        folder.writePage(manga, "en", 0, "k", byteArrayOf(1)) { true } shouldBe PageWrite.NOT_STORED
    }

    @Test
    fun `a units file a write left set aside is read back after a restart`() = runTest {
        val novel = chapter(EntryId.Novel(1L))
        folder.write(novel, "en", mapOf("a" to "A"))
        val units = onDisk(".en.json")
        val _ = units.renameTo(File(units.path + ".old"))

        newFolder().read(novel, "en") shouldBe mapOf("a" to "A")
    }

    @Test
    fun `deleting a chapter's units leaves its pages, the records, the epochs and the other chapters`() = runTest {
        val one = chapter(EntryId.Manga(1L))
        val two = one.copy(chapterId = 8L, chapterUrl = "/c/2")
        folder.write(one, "en", mapOf("a" to "A"))
        // What a killed write left beside it
        File(onDisk(".en.json").path + "_tmp").writeText("{}")
        folder.write(one, "ja", mapOf("a" to "A"))
        folder.write(two, "en", mapOf("b" to "B"))
        val _ = folder.writePage(one, "en", 0, "k", byteArrayOf(1)) { true }
        val _ = folder.finish(one, "en", "One")
        folder.updateEpochs(one.owner) { SeriesEpochs("epoch") }

        folder.deleteUnits(listOf(one))

        val fresh = newFolder()
        listOf(fresh.read(one, "en"), fresh.read(one, "ja"), fresh.read(two, "en")) shouldBe
            listOf(emptyMap(), emptyMap(), mapOf("b" to "B"))
        root.walk().count { it.name.endsWith("_tmp") } shouldBe 0
        (fresh.readPage(one, "en", 0, "k") as KeptPage.Bytes).bytes.toList() shouldBe listOf<Byte>(1)
        fresh.finished(listOf(one), "en") shouldBe mapOf(one.chapterId to "One")
        fresh.keptEpochs(one.owner) shouldBe SeriesEpochs("epoch")
    }

    // Translate again deletes only the units here: its new epoch names a new record, which replaces the old one
    @ParameterizedTest(name = "{0}: record kept {1}, page kept {2}")
    @CsvSource(
        "Delete translation, false, false",
        "Translate again, true, true",
        "Clear translations, false, false",
        "the page drawn again, true, false",
        "the page read again, false, true",
    )
    fun `a page's read record goes with what each verb removes, and each kind replaces only its own`(
        verb: String,
        recordKept: Boolean,
        pageKept: Boolean,
    ) = runTest {
        val manga = chapter(EntryId.Manga(1L))
        val _ = folder.writePage(manga, "en", 3, "k", byteArrayOf(1)) { true }
        val _ = folder.writeRecord(manga, "en", 3, "r", byteArrayOf(2)) { true }

        when (verb) {
            "Delete translation" -> folder.delete(listOf(manga))
            "Translate again" -> folder.deleteUnits(listOf(manga))
            "Clear translations" -> TranslationStorage(NoCache, folder).clear()
            "the page drawn again" -> folder.writePage(manga, "en", 3, "k2", byteArrayOf(3)) { true }
            else -> folder.writeRecord(manga, "en", 3, "r2", byteArrayOf(4)) { true }
        }

        val fresh = newFolder()
        (fresh.readRecord(manga, "en", 3, "r") is KeptPage.Bytes) shouldBe recordKept
        (fresh.readPage(manga, "en", 3, "k") is KeptPage.Bytes) shouldBe pageKept
    }

    @Test
    fun `a read record from a plan begun before the latest is not kept`() = runTest {
        val manga = chapter(EntryId.Manga(1L))
        val storage = TranslationStorage(NoCache, folder)
        val late = storage.session()
        storage.planPages(manga, "en", "new", storage.planStamp())

        val _ = late.writeRecord(manga, "en", 3, "r", "old", byteArrayOf(1))

        folder.readRecord(manga, "en", 3, "r") shouldBe KeptPage.None
    }

    // A plan begun before the renewal answers under the old epoch, so what it files would bring a deleted file back
    @ParameterizedTest(name = "renewed by {0}")
    @ValueSource(strings = ["chapter", "series"])
    fun `units from a plan begun before a renewal are not filed after the old ones were deleted`(by: String) =
        runTest {
            val novel = chapter(EntryId.Novel(1L))
            val storage = TranslationStorage(NoCache, folder)
            val stale = storage.planStamp()
            if (by == "series") storage.renewed(novel.owner) else storage.renewed(listOf(novel))
            storage.deleteUnits(listOf(novel))

            storage.session().write(novel, "en", mapOf("a" to "old"), stale)
            storage.session().write(novel, "en", mapOf("b" to "new"), storage.planStamp())

            newFolder().read(novel, "en") shouldBe mapOf("b" to "new")
        }

    // A plan begun after the renewal may file before the delete for it runs, and its units are not to be paid again
    @ParameterizedTest(name = "renewed by {0}")
    @ValueSource(strings = ["chapter", "series"])
    fun `units a plan filed after the renewal outlast the delete for it`(by: String) = runTest {
        val novel = chapter(EntryId.Novel(1L))
        val storage = TranslationStorage(NoCache, folder)
        if (by == "series") storage.renewed(novel.owner) else storage.renewed(listOf(novel))
        storage.session().write(novel, "en", mapOf("a" to "new"), storage.planStamp())

        if (by == "series") storage.deleteUnits(novel.owner) else storage.deleteUnits(listOf(novel))

        newFolder().read(novel, "en") shouldBe mapOf("a" to "new")
    }

    @Test
    fun `a renewal taken back leaves the one before it standing`() = runTest {
        val novel = chapter(EntryId.Novel(1L))
        val storage = TranslationStorage(NoCache, folder)
        val stale = storage.planStamp()
        val _ = storage.renewed(listOf(novel))
        val between = storage.planStamp()
        val takeBack = storage.renewed(listOf(novel))

        takeBack()
        storage.session().write(novel, "en", mapOf("a" to "old"), stale)
        storage.session().write(novel, "en", mapOf("b" to "current"), between)

        newFolder().read(novel, "en") shouldBe mapOf("b" to "current")
    }

    // Two renewals of one series that both fail, the first taken back while the second still stood, leave neither
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["listed twice", "two failing"])
    fun `renewals taken back leave the renewal that stood before them`(case: String) = runTest {
        val novel = chapter(EntryId.Novel(1L))
        val storage = TranslationStorage(NoCache, folder)
        val before = storage.planStamp()
        if (case == "listed twice") {
            storage.renewed(listOf(novel, novel))()
        } else {
            val first = storage.renewed(listOf(novel))
            val second = storage.renewed(listOf(novel))
            first()
            second()
        }

        storage.session().write(novel, "en", mapOf("a" to "A"), before)

        newFolder().read(novel, "en") shouldBe mapOf("a" to "A")
    }

    // A write already checked current lands whole before the delete, or the delete would miss it
    @Test
    fun `a delete waits for a units write already under way`() = runTest {
        val novel = chapter(EntryId.Novel(1L))
        val writing = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val files = object : TranslationFilesStub() {
            override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()
            override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) {
                writing.await()
                events += "written"
            }
            override suspend fun deleteUnits(chapters: List<TranslatedChapter>) {
                events += "deleted"
            }
        }
        val storage = TranslationStorage(NoCache, files)
        val write = launch { storage.session().write(novel, "en", mapOf("a" to "A"), storage.planStamp()) }
        runCurrent()

        val delete = launch { storage.deleteUnits(listOf(novel)) }
        runCurrent()
        writing.complete(Unit)
        listOf(write, delete).joinAll()

        events shouldBe listOf("written", "deleted")
    }

    @Test
    fun `a units file whose set-aside copy could not be deleted is kept, so the copy never comes back alone`() =
        runTest {
            val novel = chapter(EntryId.Novel(1L))
            folder.write(novel, "en", mapOf("a" to "A"))
            // A folder under the aside's name, which no file delete takes
            File(onDisk(".en.json").path + ".old").mkdir()

            folder.deleteUnits(listOf(novel))

            newFolder().read(novel, "en") shouldBe mapOf("a" to "A")
        }

    private object NoCache : TranslationCacheRepository {
        override suspend fun get(keys: Collection<String>) = emptyMap<String, String>()
        override suspend fun put(entries: Map<String, String>) = Unit
        override suspend fun clear() = Unit
    }

    @Test
    fun `kept pages are hidden from gallery apps, after Clear translations too`() = runTest {
        val manga = chapter(EntryId.Manga(1L))
        val _ = folder.writePage(manga, "en", 0, "k", byteArrayOf(1)) { true }
        val first = File(root, ".nomedia").exists()

        folder.clearAll()
        val _ = folder.writePage(manga, "en", 0, "k", byteArrayOf(1)) { true }

        (first to File(root, ".nomedia").exists()) shouldBe (true to true)
    }

    @Test
    fun `a finished chapter keeps its translated name until its translation is deleted`() = runTest {
        val one = chapter(EntryId.Novel(1L))
        val two = one.copy(chapterId = 8L, chapterName = "Chapter 2", chapterUrl = "/c/2")
        folder.finish(one, "en", "One")
        folder.finish(one, "en", null)
        folder.finish(two, "en", null)
        val before = folder.finished(listOf(one, two), "en")

        folder.delete(listOf(one))

        before shouldBe mapOf(7L to "One", 8L to "")
        folder.finished(listOf(one, two), "en") shouldBe mapOf(8L to "")
    }

    // The run announces only a changed record, or a reader drawing a finished chapter again would set itself off again
    @Test
    fun `recording a chapter finished says whether the record changed`() = runTest {
        val one = chapter(EntryId.Novel(1L))

        val changed = listOf(null, null, "One", null).map { name -> folder.finish(one, "en", name) }

        changed shouldBe listOf(true, false, true, false)
    }

    @Test
    fun `a chapter its source renamed keeps its translation and its finished mark`() = runTest {
        val before = chapter(EntryId.Novel(1L))
        folder.write(before, "en", mapOf("a" to "A"))
        folder.finish(before, "en", "One")
        val renamed = before.copy(chapterName = "Chapter 1: The Gate")

        newFolder().read(renamed, "en") shouldBe mapOf("a" to "A")
        newFolder().finished(listOf(renamed), "en") shouldBe mapOf(7L to "One")
    }

    @Test
    fun `finished chapters are read back from disk by language, until the series' marks are dropped`() = runTest {
        val one = chapter(EntryId.Manga(1L))
        folder.finish(one, "en", "One")
        val reopened = newFolder()
        val read = listOf(reopened.finished(listOf(one), "en"), reopened.finished(listOf(one), "de"))

        reopened.dropFinished(one.owner)

        read shouldBe listOf(mapOf(7L to "One"), emptyMap())
        newFolder().finished(listOf(one), "en") shouldBe emptyMap()
    }

    @Test
    fun `Clear translations takes every record, one already read included`() = runTest {
        val one = chapter(EntryId.Novel(1L))
        val two = one.copy(chapterId = 8L, chapterName = "Chapter 2", chapterUrl = "/c/2")
        folder.finish(one, "en", "One")
        val before = folder.finished(listOf(one, two), "en")

        folder.clearAll()
        // Its folder made again by the next chapter to finish
        folder.finish(two, "en", "Two")

        (before to folder.finished(listOf(one, two), "en")) shouldBe (mapOf(7L to "One") to mapOf(8L to "Two"))
    }

    @Test
    fun `a series' epochs are read back from its folder, none where it keeps none`() = runTest {
        val manga = chapter(EntryId.Manga(1L)).owner
        val novel = chapter(EntryId.Novel(1L)).owner

        folder.updateEpochs(manga) { SeriesEpochs("series", mapOf("/c/1" to "chapter")) }

        listOf(newFolder().keptEpochs(manga), newFolder().keptEpochs(novel)) shouldBe
            listOf(SeriesEpochs("series", mapOf("/c/1" to "chapter")), SeriesEpochs())
    }
}

/** What [series]' folder keeps of its epochs, null when it could not be read; nothing is written. */
suspend fun TranslationFiles.keptEpochs(series: TranslatedSeries): SeriesEpochs? {
    var kept: SeriesEpochs? = null
    updateEpochs(series) {
        kept = it
        null
    }
    return kept
}
