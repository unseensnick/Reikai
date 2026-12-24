package reikai.translate

import android.media.MediaScannerConnection
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.util.lang.Hash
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
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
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
        writeOldEpochs(manga.owner, SeriesEpochs("renewed"))

        withFiles shouldBe KeptSeries.NO_EPOCHS
        newFolder().keepsSeries(manga.owner) shouldBe KeptSeries.EPOCHS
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

            kept.map { it.keptBytes()?.toList() } shouldBe listOf(null, listOf<Byte>(2))
            folder.readPage(manga, "en", 4, "new") shouldBe KeptPage.None
        }

    @Test
    fun `a page from a plan begun before the latest keeps nothing, and the newer page stays`() =
        runTest {
            val manga = chapter(EntryId.Manga(1L))
            val storage = TranslationStorage(NoCache, folder, NoPendingCarries)
            val older = storage.planStamp()
            val late = storage.session()
            val newer = storage.planStamp()
            storage.planPages(manga, "en", "new", newer)
            // The older plan records last, as one that waited longer on the settings would
            storage.planPages(manga, "en", "old", older)
            val _ = storage.session().writePage(manga, "en", 3, "k-new", newer, "new", byteArrayOf(2))

            val _ = late.writePage(manga, "en", 3, "k-old", older, "old", byteArrayOf(1))

            listOf(folder.readPage(manga, "en", 3, "k-new"), folder.readPage(manga, "en", 3, "k-old"))
                .map { it.keptBytes()?.toList() } shouldBe listOf(listOf<Byte>(2), null)
        }

    @Test
    fun `a page from a run begun before Clear translations is not kept`() = runTest {
        val manga = chapter(EntryId.Manga(1L))
        val storage = TranslationStorage(NoCache, folder, NoPendingCarries)
        val before = storage.session()
        val _ = storage.clear()

        val _ = before.writePage(manga, "en", 3, "k", storage.planStamp(), "d", byteArrayOf(1))

        folder.readPage(manga, "en", 3, "k") shouldBe KeptPage.None
    }

    // The one file of the kind on disk, as the folder hashes its names
    private fun onDisk(suffix: String) = root.walk().single { it.name.endsWith(suffix) }

    private fun writeOldEpochs(series: TranslatedSeries, epochs: SeriesEpochs) = writeOldEpochs(root, series, epochs)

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
    fun `deleting a chapter takes all it keeps in every language and leaves the other chapters and old epochs`() =
        runTest {
            val one = chapter(EntryId.Manga(1L))
            val two = one.copy(chapterId = 8L, chapterUrl = "/c/2")
            folder.write(one, "en", mapOf("a" to "A"))
            // What a killed write left beside it
            File(onDisk(".en.json").path + "_tmp").writeText("{}")
            folder.write(one, "ja", mapOf("c" to "C"))
            folder.write(two, "en", mapOf("b" to "B"))
            val _ = folder.writePage(one, "en", 0, "k", byteArrayOf(1)) { true }
            val _ = folder.finish(one, "en", "One")
            writeOldEpochs(one.owner, SeriesEpochs("epoch"))
            val listed = newFolder().storedKeys(listOf(one))

            newFolder().delete(listOf(one))

            val fresh = newFolder()
            listed shouldBe setOf("a", "c")
            listOf(fresh.read(one, "en"), fresh.read(one, "ja"), fresh.read(two, "en")) shouldBe
                listOf(emptyMap(), emptyMap(), mapOf("b" to "B"))
            root.walk().count { it.name.endsWith("_tmp") } shouldBe 0
            fresh.readPage(one, "en", 0, "k") shouldBe KeptPage.None
            fresh.finished(listOf(one), "en") shouldBe emptyMap()
            fresh.readEpochs(one.owner) shouldBe SeriesEpochs("epoch")
        }

    // A record kept after a delete would be found again by its key
    @ParameterizedTest(name = "{0}: record kept {1}, page kept {2}")
    @CsvSource(
        "Delete translation, false, false",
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
            "Clear translations" -> TranslationStorage(NoCache, folder, NoPendingCarries).clear()
            "the page drawn again" -> folder.writePage(manga, "en", 3, "k2", byteArrayOf(3)) { true }
            else -> folder.writeRecord(manga, "en", 3, "r2", byteArrayOf(4)) { true }
        }

        val fresh = newFolder()
        (fresh.readRecord(manga, "en", 3, "r").keptBytes() != null) shouldBe recordKept
        (fresh.readPage(manga, "en", 3, "k").keptBytes() != null) shouldBe pageKept
    }

    // Paid for, so an unfinished page stays until the page is kept whole or the user deletes it, and takes nothing away
    @ParameterizedTest(name = "{0}: unfinished kept {1}, earlier page kept {2}")
    @CsvSource(
        "nothing since, true, true",
        "the page kept whole, false, false",
        "the page kept whole under other settings, false, false",
        "another page kept whole, true, true",
        "its read record kept, true, true",
        "unfinished again under other settings, true, true",
        "Translate again, true, true",
        "Delete translation, false, false",
        "Clear translations, false, false",
    )
    fun `an unfinished page goes only as its page is kept whole or its translation deleted`(
        event: String,
        unfinishedKept: Boolean,
        earlierKept: Boolean,
    ) = runTest {
        val manga = chapter(EntryId.Manga(1L))
        val storage = TranslationStorage(MemoryTranslationCache(), folder, NoPendingCarries)
        val _ = folder.writePage(manga, "en", 3, "earlier", byteArrayOf(1)) { true }
        val _ = folder.writeUnfinishedPage(manga, "en", 3, "k", byteArrayOf(2)) { true }

        when (event) {
            "the page kept whole" -> folder.writePage(manga, "en", 3, "k", byteArrayOf(3)) { true }
            "the page kept whole under other settings" ->
                folder.writePage(manga, "en", 3, "k2", byteArrayOf(3)) { true }
            "another page kept whole" -> folder.writePage(manga, "en", 30, "k", byteArrayOf(3)) { true }
            "its read record kept" -> folder.writeRecord(manga, "en", 3, "r", byteArrayOf(3)) { true }
            "unfinished again under other settings" ->
                folder.writeUnfinishedPage(manga, "en", 3, "k2", byteArrayOf(3)) { true }
            "Translate again" -> storage.renew(listOf(manga), "en") {}
            "Delete translation" -> storage.forget(listOf(manga)) {}
            "Clear translations" -> storage.clear()
        }

        val fresh = newFolder()
        (fresh.readUnfinishedPage(manga, "en", 3, "k").keptBytes() != null) shouldBe unfinishedKept
        (fresh.readPage(manga, "en", 3, "earlier").keptBytes() != null) shouldBe earlierKept
    }

    // A page read whole was paid for in full, so a newer first reading never takes its place on screen
    @ParameterizedTest(name = "whole {0}, unfinished {1}, Translate again {2}: counts {3}, shown {4}")
    @CsvSource(
        "false, false, false, , ",
        "false, true,  false, , 2",
        "true,  true,  false, 1, 1",
        "false, true,  true,  , 2",
        "true,  true,  true,  , 1",
        "true,  false, true,  , 1",
    )
    fun `a whole page is shown over an unfinished one, which never counts as kept`(
        whole: Boolean,
        unfinished: Boolean,
        renewed: Boolean,
        counts: Byte?,
        shown: Byte?,
    ) = runTest {
        val manga = chapter(EntryId.Manga(1L))
        val storage = TranslationStorage(MemoryTranslationCache(), folder, NoPendingCarries)
        if (whole) {
            val _ = folder.writePage(manga, "en", 3, "k", byteArrayOf(1)) { true }
        }
        if (renewed) storage.renew(listOf(manga), "en") {}
        val stamp = storage.planStamp()
        if (unfinished) {
            val _ = storage.session().writeUnfinishedPage(manga, "en", 3, "k", stamp, "d", byteArrayOf(2))
        }

        val kept = storage.session().readPage(manga, "en", 3, "k").keptBytes()?.single()
        val before = storage.session().previousPage(manga, "en", 3, "k", null).keptBytes()?.single()

        kept shouldBe counts
        (kept ?: before) shouldBe shown
    }

    @Test
    fun `a read record from a plan begun before the latest is not kept`() = runTest {
        val manga = chapter(EntryId.Manga(1L))
        val storage = TranslationStorage(NoCache, folder, NoPendingCarries)
        val late = storage.session()
        storage.planPages(manga, "en", "new", storage.planStamp())

        val _ = late.writeRecord(manga, "en", 3, "r", storage.planStamp(), "old", byteArrayOf(1))

        folder.readRecord(manga, "en", 3, "r") shouldBe KeptPage.None
    }

    // Delete translation and Translate again renew before they delete, so a run still drawing then must keep nothing
    @ParameterizedTest(name = "{0}, renewed by {1}")
    @CsvSource(
        "units, chapter",
        "units, Translate again",
        "finished mark, chapter",
        "finished mark, Translate again",
        "page, chapter",
        "page, Translate again",
        "read record, chapter",
        "read record, Translate again",
    )
    fun `no write of a run planned before a renewal is kept, whichever it is`(write: String, by: String) = runTest {
        val manga = chapter(EntryId.Manga(1L))
        val storage = TranslationStorage(NoCache, folder, NoPendingCarries)
        val stale = storage.planStamp()
        storage.planPages(manga, "en", "d", stale)
        val _ = if (by == "Translate again") storage.renew(listOf(manga), "en") {} else storage.forget(listOf(manga)) {}
        val session = storage.session()

        val _ = when (write) {
            "units" -> session.write(manga, "en", mapOf("a" to "A"), stale)
            "finished mark" -> session.finish(manga, "en", "One", stale)
            "page" -> session.writePage(manga, "en", 3, "k", stale, "d", byteArrayOf(1))
            else -> session.writeRecord(manga, "en", 3, "r", stale, "d", byteArrayOf(1))
        }

        val fresh = newFolder()
        mapOf(
            "units" to fresh.read(manga, "en").orEmpty().isNotEmpty(),
            "finished mark" to fresh.finished(listOf(manga), "en").orEmpty().isNotEmpty(),
            "page" to (fresh.readPage(manga, "en", 3, "k").keptBytes() != null),
            "read record" to (fresh.readRecord(manga, "en", 3, "r").keptBytes() != null),
        ).filterValues { it }.keys shouldBe emptySet()
    }

    // What a plan begun before the forget files would bring the deleted answers back, found by their keys
    @ParameterizedTest(name = "forgotten by {0}")
    @ValueSource(strings = ["Delete translation", "Translate again"])
    fun `units from a plan begun before a forget are not filed, and a later plan's are`(by: String) =
        runTest {
            val novel = chapter(EntryId.Novel(1L))
            val storage = TranslationStorage(NoCache, folder, NoPendingCarries)
            val stale = storage.planStamp()
            val _ = if (by ==
                "Translate again"
            ) {
                storage.renew(listOf(novel), "en") {}
            } else {
                storage.forget(listOf(novel)) {}
            }

            storage.session().write(novel, "en", mapOf("a" to "old"), stale)
            storage.session().write(novel, "en", mapOf("b" to "new"), storage.planStamp())

            newFolder().read(novel, "en") shouldBe mapOf("b" to "new")
        }

    // A write already checked current lands whole before the delete, or the delete would miss it
    @Test
    fun `a delete waits for a units write already under way`() = runTest {
        val novel = chapter(EntryId.Novel(1L))
        val writing = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val files = object : TranslationFilesStub() {
            override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()
            override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>): Boolean {
                writing.await()
                events += "written"
                return true
            }
            override suspend fun delete(chapters: List<TranslatedChapter>): Boolean {
                events += "deleted"
                return true
            }
        }
        val storage = TranslationStorage(NoCache, files, NoPendingCarries)
        val write = launch { storage.session().write(novel, "en", mapOf("a" to "A"), storage.planStamp()) }
        runCurrent()

        val delete = launch { val _ = storage.forget(listOf(novel)) {} }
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

            folder.delete(listOf(novel))

            newFolder().read(novel, "en") shouldBe mapOf("a" to "A")
        }

    private object NoCache : TranslationCacheRepository {
        override suspend fun get(keys: Collection<String>) = emptyMap<String, String>()
        override suspend fun put(entries: Map<String, String>, chapter: CachedChapter?) = Unit
        override suspend fun forget(
            keys: Collection<String>,
            chapters: Collection<CachedChapter>,
        ) { }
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
    fun `finished chapters are read back from disk by language, until the chapter's marks are dropped`() = runTest {
        val one = chapter(EntryId.Manga(1L))
        folder.finish(one, "en", "One")
        val reopened = newFolder()
        val read = listOf(reopened.finished(listOf(one), "en"), reopened.finished(listOf(one), "de"))

        val _ = reopened.delete(listOf(one))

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

        writeOldEpochs(manga, SeriesEpochs("series", mapOf("/c/1" to "chapter")))

        listOf(newFolder().readEpochs(manga), newFolder().readEpochs(novel)) shouldBe
            listOf(SeriesEpochs("series", mapOf("/c/1" to "chapter")), SeriesEpochs())
    }
}

/** [series]' old epochs in [root]'s storage folder, as a build that wrote them left them. */
fun writeOldEpochs(root: File, series: TranslatedSeries, epochs: SeriesEpochs) {
    val dir =
        File(
            root,
            "${series.series.storedType.name.lowercase()}/${series.source}/${Hash.sha256(series.seriesUrl).take(16)}",
        )
    dir.mkdirs()
    File(dir, "series.json").writeText(Json.encodeToString(SeriesEpochs.serializer(), epochs))
}
