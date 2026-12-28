package eu.kanade.tachiyomi.data.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.data.backup.create.creators.MangaBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.NovelBackupCreator
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.backup.ReleaseBackupStore
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.novel.NovelHistoryRepositoryImpl
import reikai.data.novel.NovelRepositoryImpl
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.NoChapterTombstoneRepository
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.chapter.NoVolumePicks
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.library.FakeLibraryHiddenRepository
import reikai.domain.library.FakeLibraryManualOrderRepository
import reikai.domain.library.StoredType
import reikai.domain.novel.local.NoLocalNovelLanguages
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelTrack
import reikai.domain.readinglog.NoReadingPace
import reikai.domain.translate.noTranslationBackup
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.model.Track
import kotlin.time.Instant

/**
 * The backup format keeps writing 0 for a date nobody knows, so a backup made here reads the same in an
 * older build and in Mihon, and a 0 from any backup restores as unknown. Each type's own creator parts and
 * restore mappers, through the real wire encoding.
 */
@OptIn(ExperimentalSerializationApi::class)
class BackupDatesConformanceTest {

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `known dates survive a backup and a restore`(type: Type) = runTest {
        type.restore(type.backUp(KNOWN)) shouldBe KNOWN.copy(readAtOnWire = KNOWN_READ_AT)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `unknown dates are written as 0 and restore as unknown`(type: Type) = runTest {
        type.restore(type.backUp(UNKNOWN)) shouldBe UNKNOWN.copy(readAtOnWire = 0L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter's duplicate mark survives a backup and a restore`(type: Type) = runTest {
        type.restoredMarks(type.backUp(KNOWN)) shouldBe mapOf(CHAPTER_URL to CopyMark.NeverSkip)
    }

    /** The dates a backup carries; [readAtOnWire] is the history time as written, which a restore merges. */
    data class Dates(
        val favoriteAt: Instant?,
        val dateFetch: Instant,
        val dateUpload: Instant?,
        val startDate: Instant?,
        val finishDate: Instant?,
        val readAt: Instant?,
        val nextUpdate: Instant?,
        val readAtOnWire: Long? = null,
    )

    // Each database also carries a Never skip mark, stored as a present row with a null group.
    enum class Type {
        MANGA {
            override suspend fun write(dates: Dates, device: MangaRestoreHarness): ByteArray {
                val manga = Manga.create().copy(
                    id = ID,
                    source = 1L,
                    url = "/m",
                    favoriteAt = dates.favoriteAt,
                    nextUpdate = dates.nextUpdate,
                )
                val chapter = Chapter.create().copy(
                    id = CHAPTER_ID,
                    mangaId = ID,
                    url = CHAPTER_URL,
                    dateFetch = dates.dateFetch,
                    dateUpload = dates.dateUpload,
                )
                val track = Track(
                    id = 1L, mangaId = ID, trackerId = 2L, remoteId = 3L, libraryId = null, title = "T",
                    lastChapterRead = 0.0, totalChapters = 0L, status = 1L, score = 0.0, remoteUrl = "",
                    startDate = dates.startDate, finishDate = dates.finishDate, private = false,
                )
                device.insert(manga) shouldBe ID
                val stored = device.insert(chapter)
                val _ = device.database.historyQueries.restoreHistory(
                    chapterId = stored.id,
                    readAt = dates.readAt,
                    readDuration = 5L,
                )
                device.database.chapter_copy_markQueries.upsertManga(ID, CHAPTER_URL, null)
                val creator = MangaBackupCreator(
                    libraryHides = FakeLibraryHiddenRepository(),
                    tombstones = NoChapterTombstoneRepository,
                    characters = FakeCharacterRepository(),
                    translationBackup = noTranslationBackup(),
                    manualOrder = FakeLibraryManualOrderRepository(),
                    mangaRepository = mockk {
                        coEvery { getExcludedScanlatorsByMangaIds(any()) } returns emptyMap()
                    },
                    chapterRepository = device.chapters,
                    categoryRepository = mockk(relaxed = true),
                    releases = ReleaseBackupStore(device.database),
                    trackRepository = mockk {
                        coEvery { getTracksByMangaIds(any()) } returns mapOf(ID to listOf(track))
                    },
                    mangaMetadataRepository = mockk { coEvery { getMetadataById(any()) } returns null },
                    customMangaInfoRepository = mockk(relaxed = true),
                    getFavorites = mockk(relaxed = true),
                    getManga = mockk(relaxed = true),
                    mergeGroupRepository = mockk(relaxed = true),
                    localVolumes = NoLocalVolumes,
                    volumePicks = NoVolumePicks,
                )
                val batch = listOf(manga to creator.base(listOf(manga)).single())
                creator.chapters(batch)
                creator.tracking(batch)
                creator.history(batch)
                return ProtoBuf.encodeToByteArray(BackupManga.serializer(), batch.single().second)
            }

            override fun restore(wire: ByteArray): Dates {
                val backup = ProtoBuf.decodeFromByteArray(BackupManga.serializer(), wire)
                val chapter = backup.chapters.single().toChapterImpl()
                val track = backup.tracking.single().getTrackImpl()
                return Dates(
                    favoriteAt = backup.getMangaImpl().favoriteAt,
                    dateFetch = chapter.dateFetch,
                    dateUpload = chapter.dateUpload,
                    startDate = track.startDate,
                    finishDate = track.finishDate,
                    readAt = backup.history.single().getHistoryImpl().readAt,
                    nextUpdate = backup.getMangaImpl().nextUpdate,
                    readAtOnWire = backup.history.single().lastRead,
                )
            }

            override suspend fun restoredMarks(wire: ByteArray): Map<String, CopyMark> =
                MangaRestoreHarness.create().use { harness ->
                    val marks = InMemoryChapterCopyMarks()
                    mangaRestorer(harness.database, copyMarks = marks)
                        .restore(listOf(ProtoBuf.decodeFromByteArray(BackupManga.serializer(), wire)), emptyList())
                    marks.loadedMarks(StoredType.MANGA).values.flatMap { it.entries }.associate { it.key to it.value }
                }
        },
        NOVEL {
            override suspend fun write(dates: Dates, device: MangaRestoreHarness): ByteArray {
                val novel = Novel.create().copy(
                    id = ID,
                    source = "s",
                    url = "/n",
                    favoriteAt = dates.favoriteAt,
                    nextUpdate = dates.nextUpdate,
                )
                val chapter = NovelChapter(
                    id = CHAPTER_ID, novelId = ID, url = CHAPTER_URL, name = "c", read = false, bookmark = false,
                    lastTextProgress = 0L, chapterNumber = 1.0, sourceOrder = 0L, dateFetch = dates.dateFetch,
                    dateUpload = dates.dateUpload, page = "",
                )
                val track = NovelTrack(
                    id = 1L, novelId = ID, trackerId = 2L, remoteId = 3L, libraryId = null, title = "T",
                    lastChapterRead = 0.0, totalChapters = 0L, status = 1L, score = 0.0, remoteUrl = "",
                    startDate = dates.startDate, finishDate = dates.finishDate, private = false,
                )
                val novels = NovelRepositoryImpl(device.database)
                novels.insert(novel) shouldBe ID
                val chapters = NovelChapterRepositoryImpl(device.database)
                val storedId = checkNotNull(chapters.insert(chapter))
                NovelHistoryRepositoryImpl(device.database).restoreHistory(storedId, dates.readAt, 5L)
                device.database.chapter_copy_markQueries.upsertNovel(ID, CHAPTER_URL, null)
                val creator = NovelBackupCreator(
                    libraryHides = FakeLibraryHiddenRepository(),
                    tombstones = NoChapterTombstoneRepository,
                    characters = FakeCharacterRepository(),
                    translationBackup = noTranslationBackup(),
                    manualOrder = FakeLibraryManualOrderRepository(),
                    novelRepository = novels,
                    novelChapterRepository = chapters,
                    categoryRepository = mockk(relaxed = true),
                    novelTrackRepository = mockk {
                        coEvery { getTracksByNovelIds(any()) } returns mapOf(ID to listOf(track))
                    },
                    mergeGroupRepository = mockk(relaxed = true),
                    customNovelInfoRepository = mockk(relaxed = true),
                    releases = ReleaseBackupStore(device.database),
                    novelSourceManager = mockk(),
                    localVolumes = NoLocalVolumes,
                    volumePicks = NoVolumePicks,
                    readingPace = NoReadingPace,
                    localNovelLanguages = NoLocalNovelLanguages,
                )
                val batch = listOf(novel to creator.base(listOf(novel)).single())
                creator.chapters(batch)
                creator.tracking(batch)
                creator.history(batch)
                return ProtoBuf.encodeToByteArray(BackupNovel.serializer(), batch.single().second)
            }

            override fun restore(wire: ByteArray): Dates {
                val backup = ProtoBuf.decodeFromByteArray(BackupNovel.serializer(), wire)
                val chapter = backup.chapters.single().toChapterImpl(ID)
                val track = backup.tracking.single().toTrackImpl(ID)
                return Dates(
                    favoriteAt = backup.toNovelImpl().favoriteAt,
                    dateFetch = chapter.dateFetch,
                    dateUpload = chapter.dateUpload,
                    startDate = track.startDate,
                    finishDate = track.finishDate,
                    readAt = backup.history.single().toRestoredHistory().readAt,
                    nextUpdate = backup.toNovelImpl().nextUpdate,
                    readAtOnWire = backup.history.single().lastRead,
                )
            }

            override suspend fun restoredMarks(wire: ByteArray): Map<String, CopyMark> {
                val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
                Database.Schema.create(driver).await()
                val database = DatabaseBindings.providesDatabase(driver)
                val marks = InMemoryChapterCopyMarks()
                try {
                    novelBackupRestorer(database, marks)
                        .restore(ProtoBuf.decodeFromByteArray(BackupNovel.serializer(), wire), emptyList())
                } finally {
                    driver.close()
                }
                return marks.loadedMarks(StoredType.NOVELS).values.flatMap { it.entries }.associate {
                    it.key to
                        it.value
                }
            }
        },
        ;

        suspend fun backUp(dates: Dates) = MangaRestoreHarness.create().use { write(dates, it) }

        protected abstract suspend fun write(dates: Dates, device: MangaRestoreHarness): ByteArray

        abstract fun restore(wire: ByteArray): Dates

        /** The duplicate marks the type's real restorer stores from the wire. */
        abstract suspend fun restoredMarks(wire: ByteArray): Map<String, CopyMark>
    }

    private companion object {
        const val ID = 1L
        const val CHAPTER_ID = 10L
        const val CHAPTER_URL = "/c/1"
        const val KNOWN_READ_AT = 6_000L

        val KNOWN = Dates(
            favoriteAt = Instant.fromEpochMilliseconds(1_000L),
            dateFetch = Instant.fromEpochMilliseconds(2_000L),
            dateUpload = Instant.fromEpochMilliseconds(3_000L),
            startDate = Instant.fromEpochMilliseconds(4_000L),
            finishDate = Instant.fromEpochMilliseconds(5_000L),
            readAt = Instant.fromEpochMilliseconds(KNOWN_READ_AT),
            nextUpdate = Instant.fromEpochMilliseconds(7_000L),
        )

        // In the library with no recorded add date, and every other date unknown
        val UNKNOWN = Dates(
            favoriteAt = Manga.UNKNOWN_FAVORITE_AT,
            dateFetch = Instant.fromEpochMilliseconds(2_000L),
            dateUpload = null,
            startDate = null,
            finishDate = null,
            readAt = null,
            nextUpdate = null,
        )
    }
}
