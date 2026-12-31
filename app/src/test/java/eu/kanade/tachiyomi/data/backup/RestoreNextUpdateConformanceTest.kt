package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.restore.restorers.NovelRestorer
import eu.kanade.tachiyomi.util.lang.toLocalDate
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZoneContext
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.backup.ReleaseBackupStore
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.novel.NovelHistoryRepositoryImpl
import reikai.data.novel.NovelRepositoryImpl
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.NoChapterNumberOverrides
import reikai.domain.chapter.NoChapterTombstoneRepository
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.chapter.NoVolumePicks
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.db.PassThroughTransactions
import reikai.domain.library.FakeLibraryManualOrderRepository
import reikai.domain.merge.RestoreMergeGroups
import reikai.domain.novel.local.NoLocalNovelLanguages
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelUpdate
import reikai.domain.readinglog.NoReadingLog
import reikai.domain.readinglog.NoReadingPace
import reikai.domain.translate.noTranslationBackup
import tachiyomi.domain.manga.model.Manga
import kotlin.time.Clock

/**
 * A restore keeps the next update an entry came with while it is still ahead, the device's over the
 * backup's, and predicts one otherwise, so an older backup without the field restores as it always did.
 * Each type's backup goes through the wire and its real restore over real SQL.
 */
@OptIn(ExperimentalSerializationApi::class)
class RestoreNextUpdateConformanceTest {

    private val today = Clock.System.now().toLocalDate()

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a next update still ahead in the backup is kept`(type: Type) = runTest {
        val ahead = today.plus(DatePeriod(days = 3))

        type.restore(backup = ahead, device = null) shouldBe ahead
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a backup without a next update restores the prediction`(type: Type) = runTest {
        type.restore(backup = null, device = null)!! shouldBeGreaterThan today
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a next update the backup let fall behind gives way to the prediction`(type: Type) = runTest {
        type.restore(backup = today.minus(DatePeriod(days = 10)), device = null)!! shouldBeGreaterThan today
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `the device's own next update wins over the backup's`(type: Type) = runTest {
        val device = today.plus(DatePeriod(days = 2))

        type.restore(backup = today.plus(DatePeriod(days = 5)), device = device) shouldBe device
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a next update still ahead in the backup is kept over a device copy without one`(type: Type) = runTest {
        val ahead = today.plus(DatePeriod(days = 3))

        type.restore(backup = ahead, device = null, deviceRow = true) shouldBe ahead
    }

    /** A midnight, as every version before the day was stored wrote it. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an older backup's next update restores as its day`(type: Type) = runTest {
        val ahead = today.plus(DatePeriod(days = 3))
        val midnight = ahead.atStartOfDayIn(TimeZoneContext.System.currentTimeZone()).toEpochMilliseconds()

        type.restore(backup = null, device = null, olderBackup = midnight) shouldBe ahead
    }

    enum class Type {
        MANGA {
            override suspend fun restore(
                backup: LocalDate?,
                device: LocalDate?,
                deviceRow: Boolean,
                olderBackup: Long,
            ): LocalDate? =
                MangaRestoreHarness.create().use { harness ->
                    if (deviceRow) harness.insert(Manga.create().copy(url = URL, source = 1L, nextUpdate = device))
                    val wire = BackupManga(source = 1L, url = URL, nextUpdate = backup, nextUpdateTime = olderBackup)
                    harness.restorer().restore(listOf(wire.overTheWire(BackupManga.serializer())), emptyList())
                    harness.mangas.getMangaByUrlAndSourceId(URL, 1L)!!.nextUpdate
                }
        },
        NOVEL {
            override suspend fun restore(
                backup: LocalDate?,
                device: LocalDate?,
                deviceRow: Boolean,
                olderBackup: Long,
            ): LocalDate? =
                MangaRestoreHarness.create().use { harness ->
                    val novels = NovelRepositoryImpl(harness.database)
                    if (deviceRow) {
                        val id = novels.insert(Novel.create().copy(url = URL, source = "s"))!!
                        val _ = device?.let { novels.update(NovelUpdate(id) { nextUpdate = it }) }
                    }
                    val wire = BackupNovel(source = "s", url = URL, nextUpdate = backup, nextUpdateTime = olderBackup)
                    NovelRestorer(
                        tombstones = NoChapterTombstoneRepository,
                        characters = FakeCharacterRepository(),
                        translationBackup = noTranslationBackup(),
                        manualOrder = FakeLibraryManualOrderRepository(),
                        novelRepository = novels,
                        novelChapterRepository = NovelChapterRepositoryImpl(harness.database),
                        categoryRepository = mockk(relaxed = true),
                        novelTrackRepository = mockk(relaxed = true),
                        restoreMergeGroups = RestoreMergeGroups(
                            mockk(relaxed = true),
                            PassThroughTransactions,
                            mockk(relaxed = true),
                            mockk(relaxed = true),
                        ),
                        setCustomNovelInfo = mockk(relaxed = true),
                        releases = ReleaseBackupStore(harness.database),
                        novelHistoryRepository = NovelHistoryRepositoryImpl(harness.database),
                        chapterNumberOverrides = NoChapterNumberOverrides,
                        copyMarks = InMemoryChapterCopyMarks(),
                        localVolumes = NoLocalVolumes,
                        volumePicks = NoVolumePicks,
                        readingLog = NoReadingLog,
                        readingPace = NoReadingPace,
                        localNovelLanguages = NoLocalNovelLanguages,
                    ).restore(wire.overTheWire(BackupNovel.serializer()), emptyList())
                    novels.getByUrlAndSource(URL, "s")!!.nextUpdate
                }
        },
        ;

        /** Restores an entry whose backup carries [backup] over a device copy carrying [device], if [deviceRow]. */
        abstract suspend fun restore(
            backup: LocalDate?,
            device: LocalDate?,
            deviceRow: Boolean = device != null,
            olderBackup: Long = 0L,
        ): LocalDate?
    }

    private companion object {
        const val URL = "/e"

        fun <T> T.overTheWire(serializer: KSerializer<T>): T =
            ProtoBuf.decodeFromByteArray(serializer, ProtoBuf.encodeToByteArray(serializer, this))
    }
}
