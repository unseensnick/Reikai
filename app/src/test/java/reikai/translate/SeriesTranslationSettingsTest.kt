package reikai.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeEpochFiles

/** A series' epochs, kept in its storage folder as well as the database, which loses them first. */
class SeriesTranslationSettingsTest {

    private val owner = TranslatedSeries(EntryId.Manga(1), "src", "/s")
    private val database = FakeEntryTranslationSettings()
    private val folder = FakeEpochFiles()
    private val settings = SeriesTranslationSettings(database, folder)

    @Test
    fun `a series whose database lost its epochs takes them back from its folder`() = runTest {
        folder.kept[owner] = SeriesEpochs("series", mapOf("/c" to "chapter"))

        val read = settings.of(owner)

        (read?.epoch to read?.chapterEpochs) shouldBe ("series" to mapOf("/c" to "chapter"))
        settings.of(owner.series)?.epoch shouldBe "series"
    }

    @Test
    fun `a folder that could not be read is asked again next time`() = runTest {
        folder.kept[owner] = null
        val first = settings.of(owner)?.epoch
        folder.kept[owner] = SeriesEpochs("series")

        val second = settings.of(owner)?.epoch

        (first to second) shouldBe (null to "series")
    }

    @Test
    fun `epochs only the database holds are written to a folder keeping none`() = runTest {
        val epoch = database.renewEpoch(owner.series.storedType, owner.series.rawId)

        val _ = settings.of(owner)

        folder.kept[owner] shouldBe SeriesEpochs(epoch)
    }

    @Test
    fun `a chapter forgotten before the database was filled keeps the folder's other epochs on both`() = runTest {
        folder.kept[owner] = SeriesEpochs("series", mapOf("/c" to "chapter"))

        settings.renewChapterEpochs(owner, listOf("/d"))

        val kept = folder.kept.getValue(owner)!!
        (kept.epoch to kept.chapters.keys) shouldBe ("series" to setOf("/c", "/d"))
        settings.of(owner.series)?.chapterEpochs shouldBe kept.chapters
    }

    @Test
    fun `a renew the folder could not take wins on the next read, and the folder takes it then`() = runTest {
        folder.kept[owner] = SeriesEpochs("old")
        val _ = settings.of(owner)
        folder.failsWrites = true
        settings.renewEpoch(owner)
        val renewed = database.stored(owner.series.storedType).getValue(owner.series.rawId).epoch
        folder.failsWrites = false

        val restarted = SeriesTranslationSettings(database, folder)

        restarted.of(owner)?.epoch shouldBe renewed
        folder.kept[owner] shouldBe SeriesEpochs(renewed)
        database.behind shouldBe emptySet()
    }

    @Test
    fun `a folder holding another epoch wins over the database while nothing marks it behind`() = runTest {
        database.setEpochs(owner.series.storedType, owner.series.rawId, "mine", mapOf("/a" to "mine", "/b" to "mine"))
        folder.kept[owner] = SeriesEpochs("theirs", mapOf("/a" to "theirs", "/c" to "theirs"))

        val read = settings.of(owner)

        (read?.epoch to read?.chapterEpochs) shouldBe
            ("theirs" to mapOf("/a" to "theirs", "/b" to "mine", "/c" to "theirs"))
        folder.kept[owner] shouldBe SeriesEpochs(read?.epoch, read?.chapterEpochs.orEmpty())
    }

    @Test
    fun `a restore tells open readers the series' settings changed`() = runTest {
        val told = mutableListOf<EntryId>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { settings.restored.collect { told += it } }

        settings.restore(owner, EntryTranslationSettings(promptId = "p"))

        told shouldBe listOf(owner.series)
    }
}
