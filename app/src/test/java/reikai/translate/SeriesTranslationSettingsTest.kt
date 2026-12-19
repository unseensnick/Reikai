package reikai.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.db.PassThroughTransactions
import reikai.domain.db.Transactions
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeEpochFiles
import reikai.domain.translate.TranslationFilesStub

/** A series' epochs, kept in its storage folder as well as the database, which loses them first. */
class SeriesTranslationSettingsTest {

    private val owner = TranslatedSeries(EntryId.Manga(1), "src", "/s")
    private val database = FakeEntryTranslationSettings()
    private val folder = FakeEpochFiles()
    private val settings = SeriesTranslationSettings(database, folder, PassThroughTransactions)

    private suspend fun SeriesTranslationSettings.read(owner: TranslatedSeries) =
        (matched(owner) { 0 } as SeriesTranslationSettings.Matched.Read).settings

    @Test
    fun `a series whose database lost its epochs takes them back from its folder`() = runTest {
        folder.kept[owner] = SeriesEpochs("series", mapOf("/c" to "chapter"))

        val read = settings.read(owner)

        (read?.epoch to read?.chapterEpochs) shouldBe ("series" to mapOf("/c" to "chapter"))
        settings.of(owner.series)?.epoch shouldBe "series"
    }

    @Test
    fun `a folder that could not be read is asked again next time`() = runTest {
        folder.kept[owner] = null
        val first = settings.matched(owner) { 0 }
        folder.kept[owner] = SeriesEpochs("series")

        val second = settings.read(owner)?.epoch

        (first to second) shouldBe (SeriesTranslationSettings.Matched.FolderUnreadable to "series")
    }

    @Test
    fun `epochs only the database holds are written to a folder keeping none`() = runTest {
        val epoch = database.renewEpoch(owner.series.storedType, owner.series.rawId)

        val _ = settings.read(owner)

        folder.kept[owner] shouldBe SeriesEpochs(epoch)
    }

    @Test
    fun `a chapter forgotten before the database was filled keeps the folder's other epochs on both`() = runTest {
        folder.kept[owner] = SeriesEpochs("series", mapOf("/c" to "chapter"))

        val _ = settings.renewChapterEpochs(owner, listOf("/d")) { {} }

        val kept = folder.kept.getValue(owner)!!
        (kept.epoch to kept.chapters.keys) shouldBe ("series" to setOf("/c", "/d"))
        settings.of(owner.series)?.chapterEpochs shouldBe kept.chapters
    }

    @Test
    fun `a renew the folder could not take wins on the next read, and the folder takes it then`() = runTest {
        folder.kept[owner] = SeriesEpochs("old")
        val _ = settings.read(owner)
        folder.failsWrites = true
        val _ = settings.renewEpoch(owner) { {} }
        val renewed = database.stored(owner.series.storedType).getValue(owner.series.rawId).epoch
        folder.failsWrites = false

        val restarted = SeriesTranslationSettings(database, folder, PassThroughTransactions)

        restarted.read(owner)?.epoch shouldBe renewed
        folder.kept[owner] shouldBe SeriesEpochs(renewed)
        database.behind shouldBe emptySet()
    }

    @Test
    fun `a folder holding another epoch wins over the database while nothing marks it behind`() = runTest {
        database.setEpochs(owner.series.storedType, owner.series.rawId, "mine", mapOf("/a" to "mine", "/b" to "mine"))
        folder.kept[owner] = SeriesEpochs("theirs", mapOf("/a" to "theirs", "/c" to "theirs"))

        val read = settings.read(owner)

        (read?.epoch to read?.chapterEpochs) shouldBe
            ("theirs" to mapOf("/a" to "theirs", "/b" to "mine", "/c" to "theirs"))
        folder.kept[owner] shouldBe SeriesEpochs(read?.epoch, read?.chapterEpochs.orEmpty())
    }

    // Every caller takes the database's writer first, so a sync holding the lock while it waited on the writer would
    // leave both waiting for good
    @Test
    fun `a sync takes the database's writer before the folder's lock`() = runTest {
        var inTransaction = false
        val transactions = object : Transactions {
            override suspend fun <T> run(block: suspend () -> T): T {
                inTransaction = true
                return try {
                    block()
                } finally {
                    inTransaction = false
                }
            }
        }
        val lockedInTransaction = mutableListOf<Boolean>()
        val files = object : TranslationFilesStub() {
            override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()
            override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = Unit
            override suspend fun updateEpochs(
                series: TranslatedSeries,
                written: suspend () -> Unit,
                change: suspend (SeriesEpochs?) -> SeriesEpochs?,
            ) {
                lockedInTransaction += inTransaction
                val _ = change(SeriesEpochs())
            }
        }
        val sync = SeriesTranslationSettings(database, files, transactions)

        val _ = sync.read(owner)
        val _ = sync.renewEpoch(owner) { {} }

        lockedInTransaction shouldBe listOf(true, true)
    }

    // A units write is current by its stamp, so a stamp must be ordered with the epochs it stands for
    @Test
    fun `a plan's stamp and a renewal's are taken under the writer that orders the epochs`() = runTest {
        var inTransaction = false
        val transactions = object : Transactions {
            override suspend fun <T> run(block: suspend () -> T): T {
                inTransaction = true
                return try {
                    block()
                } finally {
                    inTransaction = false
                }
            }
        }
        val sync = SeriesTranslationSettings(database, folder, transactions)
        val stampedInTransaction = mutableListOf<Boolean>()

        val _ = sync.matched(owner) { 0L.also { stampedInTransaction += inTransaction } }
        val _ = sync.renewEpoch(owner) {
            stampedInTransaction += inTransaction
            {}
        }

        stampedInTransaction shouldBe listOf(true, true)
    }

    // Recorded under the transaction that then rolled back, the renewal would drop writes whose epochs still stand
    @Test
    fun `a renewal whose transaction fails is taken back`() = runTest {
        val failing = object : Transactions {
            override suspend fun <T> run(block: suspend () -> T): T {
                val _ = block()
                error("rolled back")
            }
        }
        var recorded = false

        val _ = runCatching {
            SeriesTranslationSettings(database, folder, failing).renewEpoch(owner) {
                recorded = true
                { recorded = false }
            }
        }

        recorded shouldBe false
    }

    @Test
    fun `a restore while the folder is unreadable marks nothing, so its epoch wins over the backup's`() = runTest {
        folder.kept[owner] = null
        settings.restore(owner, EntryTranslationSettings(epoch = "backup"), folderBehind = false)
        folder.kept[owner] = SeriesEpochs("folder")

        (settings.read(owner)?.epoch to database.behind) shouldBe ("folder" to emptySet<Any>())
    }

    @Test
    fun `a restore leaves a folder marked behind to fill the epochs the database lacks, not the backup`() = runTest {
        database.behind += owner.series.storedType to owner.series.rawId
        folder.kept[owner] = SeriesEpochs("folder", mapOf("/c" to "folder"))

        settings.restore(
            owner,
            EntryTranslationSettings(epoch = "backup", chapterEpochs = mapOf("/c" to "backup")),
            folderBehind = false,
        )

        val read = settings.read(owner)
        (read?.epoch to read?.chapterEpochs) shouldBe ("folder" to mapOf("/c" to "folder"))
    }

    @Test
    fun `a restore tells open readers the series' settings changed`() = runTest {
        val told = mutableListOf<EntryId>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { settings.restored.collect { told += it } }

        settings.restore(owner, EntryTranslationSettings(promptId = "p"), folderBehind = false)

        told shouldBe listOf(owner.series)
    }

    // A backup carries epoch "backup" and chapter /c's, and whether they were newer than its folder's; this device's
    // folder holds the series as each row says before the restore (kept with no record: translated, never renewed, or
    // a renewal its folder never took; unreadable at the restore, empty after), and its database a row or none
    @ParameterizedTest(name = "folder {0}, database row {1}, backup folder behind {2}: epoch {3}, chapter /c {4}")
    @CsvSource(
        "kept with no record, false, false, , ",
        "kept with its own epoch, false, false, own, ",
        "not kept, false, false, backup, backup",
        "not kept, true, false, , ",
        "unreadable, false, false, , ",
        "kept with no record, false, true, backup, backup",
        "kept with its own epoch, false, true, own, ",
        "unreadable, false, true, , ",
        "not kept, false, true, backup, backup",
        "kept with no record, true, true, , ",
    )
    fun `a restore brings back a backup's epochs only for a series this device holds no record of`(
        folderHolds: String,
        hasRow: Boolean,
        backupBehind: Boolean,
        epoch: String?,
        chapterEpoch: String?,
    ) = runTest {
        database.stored(owner.series.storedType)
            .putAll(
                listOfNotNull(
                    EntryTranslationSettings(promptId = "p").takeIf {
                        hasRow
                    },
                ).associateBy { owner.series.rawId },
            )
        // Before the restore, then after it
        val (before, after) = mapOf(
            "kept with no record" to (SeriesEpochs() to SeriesEpochs()),
            "kept with its own epoch" to (SeriesEpochs("own") to SeriesEpochs("own")),
            "not kept" to (null to null),
            "unreadable" to (UNREADABLE to null),
        ).getValue(folderHolds)
        folder.keep(before)

        settings.restore(
            owner,
            EntryTranslationSettings(epoch = "backup", chapterEpochs = mapOf("/c" to "backup")),
            folderBehind = backupBehind,
        )
        folder.keep(after)
        val read = settings.read(owner)

        (read?.epoch to read?.chapterEpochs?.get("/c")) shouldBe (epoch to chapterEpoch)
    }

    @Test
    fun `an epoch a restore fills after the series was read reaches its folder at the next read`() = runTest {
        val _ = settings.read(owner)

        settings.restore(owner, EntryTranslationSettings(epoch = "backup"), folderBehind = false)
        val _ = settings.read(owner)

        folder.kept[owner] shouldBe SeriesEpochs("backup")
    }

    // A held copy, or none at all; [UNREADABLE] a copy that cannot be read
    private fun FakeEpochFiles.keep(epochs: SeriesEpochs?) {
        kept.remove(owner)
        epochs?.let { kept[owner] = it.takeIf { it !== UNREADABLE } }
    }

    private companion object {
        val UNREADABLE = SeriesEpochs("unreadable")
    }
}
