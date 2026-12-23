package reikai.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.db.PassThroughTransactions
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.EntryTranslationSettingsRepository.Companion.RETIRED
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeEpochFiles

/**
 * A series' epochs from before answers were keyed by what was sent, which only find those answers: read from its
 * storage folder and the database as a plan matched them then, and written by nothing but a restore and a retirement.
 */
class SeriesTranslationSettingsTest {

    private val owner = TranslatedSeries(EntryId.Manga(1), "src", "/s")
    private val database = FakeEntryTranslationSettings()
    private val folder = FakeEpochFiles()
    private val settings = SeriesTranslationSettings(database, folder, PassThroughTransactions)

    private suspend fun SeriesTranslationSettings.read(owner: TranslatedSeries) = legacyEpochs(owner)

    // The folder's copy keyed what it keeps, so it wins, unless a restore marked it behind the database's
    @ParameterizedTest(name = "folder {0}, database {1}, behind {2}: {3}")
    @CsvSource(
        "folder, , false, folder",
        "folder, database, false, folder",
        "folder, database, true, database",
        ", database, false, database",
        ", database, true, database",
        ", , false, ",
    )
    fun `the old epochs are the folder's unless the database marks it behind`(
        inFolder: String?,
        inDatabase: String?,
        behind: Boolean,
        epoch: String?,
    ) = runTest {
        folder.kept[owner] = SeriesEpochs(inFolder)
        inDatabase?.let {
            database.stored(owner.series.storedType)[owner.series.rawId] =
                EntryTranslationSettings(epoch = it)
        }
        if (behind) database.behind += owner.series.storedType to owner.series.rawId

        settings.read(owner)?.epoch shouldBe epoch
    }

    @Test
    fun `a folder that cannot be read answers no old epochs, so nothing is paid for under them`() = runTest {
        folder.kept[owner] = null

        settings.matched(owner) { 0 } shouldBe SeriesTranslationSettings.Matched.FolderUnreadable
    }

    // C36, U221, U222's class: a plan used to copy epochs between the two owners inside a transaction
    @Test
    fun `a plan writes no epoch to either copy`() = runTest {
        folder.kept[owner] = SeriesEpochs("series", mapOf("/c" to "chapter"))

        val _ = settings.matched(owner) { 0 }

        (database.stored(owner.series.storedType) to database.behind) shouldBe
            (emptyMap<Long, Any>() to emptySet<Any>())
        folder.kept[owner] shouldBe SeriesEpochs("series", mapOf("/c" to "chapter"))
    }

    // Translate again and Delete translation end the old lookup in the database, which the folder's copy cannot undo
    @ParameterizedTest(name = "{0}")
    @CsvSource("series, , ", "chapter /c, series, series/d", "chapter /d, series, ")
    fun `a retired epoch looks nothing up, though the folder still holds it`(
        retired: String,
        seriesLooks: String?,
        otherLooks: String?,
    ) = runTest {
        folder.kept[owner] = SeriesEpochs("series", mapOf("/c" to "c", "/d" to "d"))

        settings.retire(owner.series, if (retired == "series") null else listOf(retired.removePrefix("chapter ")))
        val read = settings.read(owner)!!

        SeriesTranslationSettings.legacyEpochOf(read, "/e") shouldBe seriesLooks
        SeriesTranslationSettings.legacyEpochOf(read, "/d") shouldBe otherLooks
        read.epoch.takeIf { it == RETIRED } shouldBe RETIRED.takeIf { retired == "series" }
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
        (read?.epoch to read?.chapters) shouldBe ("folder" to mapOf("/c" to "folder"))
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

        (read?.epoch to read?.chapters?.get("/c")) shouldBe (epoch to chapterEpoch)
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
