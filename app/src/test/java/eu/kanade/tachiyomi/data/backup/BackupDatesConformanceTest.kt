package eu.kanade.tachiyomi.data.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.data.backup.create.creators.MangaBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.NovelBackupCreator
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.putDetails
import eu.kanade.tachiyomi.data.backup.models.withoutFallbackLanguage
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZoneContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.backup.ReleaseBackupStore
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.novel.NovelHistoryRepositoryImpl
import reikai.data.novel.NovelRepositoryImpl
import reikai.domain.chapter.ChapterMatch
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.NoChapterTombstoneRepository
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.chapter.NoVolumePicks
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.entry.ChapterDetails
import reikai.domain.entry.SourceDetails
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
import tachiyomi.domain.chapter.model.ChapterStats
import tachiyomi.domain.chapter.model.ChapterThumbnail
import tachiyomi.domain.chapter.model.ContentAccess
import tachiyomi.domain.manga.model.ContentRating
import tachiyomi.domain.manga.model.ExternalLink
import tachiyomi.domain.manga.model.ExtraInfo
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaRating
import tachiyomi.domain.manga.model.MangaStats
import tachiyomi.domain.manga.model.MangaTracker
import tachiyomi.domain.manga.model.PreferredReadingMode
import tachiyomi.domain.track.model.Track
import tachiyomi.domain.track.model.TrackDate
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

    /** An older build reads only the first pair, which stays a time. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a backup from before exact dates restores the day it was stored for`(type: Type) = runTest {
        val restored = type.restore(type.withoutExactDates(type.backUp(KNOWN)))

        listOf(restored.startDate, restored.finishDate) shouldBe listOf(KNOWN.startDate, KNOWN.finishDate)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter's duplicate mark survives a backup and a restore`(type: Type) = runTest {
        type.restoredMarks(type.backUp(KNOWN)) shouldBe mapOf(CHAPTER_URL to CopyMark.NeverSkip)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `what the source tells of a series and its chapter survives a backup and a restore`(type: Type) = runTest {
        type.restoredDetails(listOf(type.backUp(KNOWN))) shouldBe Triple(DETAILS, CHAPTER_DETAILS, "fr")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a backup made before the source's details leaves the device's alone`(type: Type) = runTest {
        val wire = type.backUp(KNOWN)

        type.restoredDetails(listOf(wire, type.withoutDetails(wire))) shouldBe Triple(DETAILS, CHAPTER_DETAILS, "fr")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a language named more closely since the backup still restores its read mark`(type: Type) = runTest {
        MangaRestoreHarness.create().use { device ->
            val wire = type.write(KNOWN, device)
            type.nameLanguage(device, "fr-ca")

            type.restoreRead(device, wire) shouldBe true
        }
    }

    @Test
    fun `the one language Mihon writes on every chapter is not taken as the source's`() = runTest {
        fun chapter(
            url: String,
            language: String,
        ) = BackupChapter(url = url, name = url).also { it.language = language }

        listOf(chapter("a", "en"), chapter("b", "en")).withoutFallbackLanguage().map { it.language } shouldBe
            listOf(null, null)
        listOf(chapter("a", "en"), chapter("b", "fr")).withoutFallbackLanguage().map { it.language } shouldBe
            listOf("en", "fr")
    }

    /** The dates a backup carries; [readAtOnWire] is the history time as written, which a restore merges. */
    data class Dates(
        val favoriteAt: Instant?,
        val dateFetch: Instant,
        val dateUpload: Instant?,
        val startDate: TrackDate?,
        val finishDate: TrackDate?,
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
                    initialized = true,
                    details = DETAILS,
                )
                val chapter = Chapter.create().copy(
                    id = CHAPTER_ID,
                    mangaId = ID,
                    url = CHAPTER_URL,
                    dateFetch = dates.dateFetch,
                    dateUpload = dates.dateUpload,
                    match = ChapterMatch(language = "fr"),
                    details = CHAPTER_DETAILS,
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
                creator.chapters(batch, withHistory = true)
                creator.tracking(batch)
                return ProtoBuf.encodeToByteArray(BackupManga.serializer(), batch.single().second)
            }

            override fun restore(wire: ByteArray): Dates {
                val backup = ProtoBuf.decodeFromByteArray(BackupManga.serializer(), wire)
                val chapter = backup.chapters.single().toChapterImpl()
                val track = backup.tracking.single().getTrackImpl(ZONE)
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

            override fun withoutDetails(wire: ByteArray): ByteArray {
                val backup = ProtoBuf.decodeFromByteArray(BackupManga.serializer(), wire)
                backup.putDetails(SourceDetails.NONE)
                backup.chapters.single().apply {
                    putDetails(ChapterDetails.NONE)
                    language = null
                }
                return ProtoBuf.encodeToByteArray(BackupManga.serializer(), backup)
            }

            override suspend fun restoredDetails(wires: List<ByteArray>) = MangaRestoreHarness.create().use { device ->
                wires.forEach {
                    device.restorer().restore(
                        listOf(ProtoBuf.decodeFromByteArray(BackupManga.serializer(), it)),
                        emptyList(),
                    )
                }
                val manga = device.mangas.getMangaByUrlAndSourceId("/m", 1L)!!
                val chapter = device.chapters.getChapterByMangaId(manga.id).single()
                Triple(manga.details, chapter.details, chapter.match.language)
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
                    initialized = true,
                    details = DETAILS,
                )
                val chapter = NovelChapter(
                    id = CHAPTER_ID, novelId = ID, url = CHAPTER_URL, name = "c", read = false, bookmark = false,
                    lastTextProgress = 0L, chapterNumber = 1.0, sourceOrder = 0L, dateFetch = dates.dateFetch,
                    dateUpload = dates.dateUpload, page = "", match = ChapterMatch(language = "fr"),
                    details = CHAPTER_DETAILS,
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
                creator.chapters(batch, withHistory = true)
                creator.tracking(batch)
                return ProtoBuf.encodeToByteArray(BackupNovel.serializer(), batch.single().second)
            }

            override fun restore(wire: ByteArray): Dates {
                val backup = ProtoBuf.decodeFromByteArray(BackupNovel.serializer(), wire)
                val chapter = backup.chapters.single().toChapterImpl(ID)
                val track = backup.tracking.single().toTrackImpl(ID, ZONE)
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

            override fun withoutDetails(wire: ByteArray): ByteArray {
                val backup = ProtoBuf.decodeFromByteArray(BackupNovel.serializer(), wire)
                backup.putDetails(SourceDetails.NONE)
                backup.chapters.single().apply {
                    putDetails(ChapterDetails.NONE)
                    language = null
                }
                return ProtoBuf.encodeToByteArray(BackupNovel.serializer(), backup)
            }

            override suspend fun restoredDetails(wires: List<ByteArray>) = MangaRestoreHarness.create().use { device ->
                wires.forEach {
                    novelBackupRestorer(device.database, InMemoryChapterCopyMarks())
                        .restore(ProtoBuf.decodeFromByteArray(BackupNovel.serializer(), it), emptyList())
                }
                val novel = NovelRepositoryImpl(device.database).getByUrlAndSource("/n", "s")!!
                val chapter = NovelChapterRepositoryImpl(device.database).getByNovelId(novel.id).single()
                Triple(novel.details, chapter.details, chapter.match.language)
            }
        },
        ;

        suspend fun backUp(dates: Dates) = MangaRestoreHarness.create().use { write(dates, it) }

        abstract suspend fun write(dates: Dates, device: MangaRestoreHarness): ByteArray

        /** Stores [language] as the chapter's, as a refresh does. */
        suspend fun nameLanguage(device: MangaRestoreHarness, language: String) = when (this) {
            MANGA -> device.database.chapterQueries.setLanguage(CHAPTER_ID, language)
            NOVEL -> device.database.novel_chaptersQueries.setLanguage(CHAPTER_ID, language)
        }

        /** Whether the chapter reads as read once [wire], with it read, is restored over [device]. */
        suspend fun restoreRead(device: MangaRestoreHarness, wire: ByteArray): Boolean = when (this) {
            MANGA -> {
                val backup = ProtoBuf.decodeFromByteArray(BackupManga.serializer(), wire)
                backup.chapters.single().read = true
                device.restorer().restore(listOf(backup), emptyList())
                device.chapters.getChapterByMangaId(ID).single().read
            }
            NOVEL -> {
                val backup = ProtoBuf.decodeFromByteArray(BackupNovel.serializer(), wire)
                backup.chapters.single().read = true
                novelBackupRestorer(device.database, InMemoryChapterCopyMarks()).restore(backup, emptyList())
                NovelChapterRepositoryImpl(device.database).getByNovelId(ID).single().read
            }
        }

        abstract fun restore(wire: ByteArray): Dates

        /** The duplicate marks the type's real restorer stores from the wire. */
        abstract suspend fun restoredMarks(wire: ByteArray): Map<String, CopyMark>

        /** [wire] as a build that kept tracker dates as times wrote it. */
        fun withoutExactDates(wire: ByteArray): ByteArray = when (this) {
            MANGA -> {
                val backup = ProtoBuf.decodeFromByteArray(BackupManga.serializer(), wire)
                backup.tracking.single().apply {
                    startDate = null
                    finishDate = null
                }
                ProtoBuf.encodeToByteArray(BackupManga.serializer(), backup)
            }
            NOVEL -> {
                val backup = ProtoBuf.decodeFromByteArray(BackupNovel.serializer(), wire)
                backup.tracking.single().apply {
                    startedOn = null
                    finishedOn = null
                }
                ProtoBuf.encodeToByteArray(BackupNovel.serializer(), backup)
            }
        }

        /** [wire] as a build that knew nothing of the source's details wrote it. */
        abstract fun withoutDetails(wire: ByteArray): ByteArray

        /** The series' details, its chapter's and the chapter's language once each of [wires] is restored in turn. */
        abstract suspend fun restoredDetails(wires: List<ByteArray>): Triple<SourceDetails, ChapterDetails, String?>
    }

    private companion object {
        const val ID = 1L
        val ZONE = TimeZoneContext.System.currentTimeZone()
        const val CHAPTER_ID = 1L
        const val CHAPTER_URL = "/c/1"
        const val KNOWN_READ_AT = 6_000L

        val DETAILS = SourceDetails(
            altTitles = listOf("Other, title", "Third"),
            banner = "https://example.com/b.jpg",
            language = "en",
            originalLanguage = "ja",
            contentRating = ContentRating.Teen,
            rating = MangaRating(87, 1200),
            preferredReadingMode = PreferredReadingMode.LongStrip,
            externalLinks = listOf(ExternalLink("Shop", "https://example.com", "en")),
            extraInfo = listOf(ExtraInfo("Final chapter", "12")),
            trackers = mapOf(MangaTracker.AniList to "30002"),
            stats = MangaStats(views = 5, likes = 6, followers = 9),
        )
        val CHAPTER_DETAILS = ChapterDetails(
            contentAccess = ContentAccess.Scheduled(Instant.fromEpochMilliseconds(8_000L)),
            note = "Side story",
            thumbnail = ChapterThumbnail.of("https://example.com/t.jpg", 1.5),
            stats = ChapterStats(views = 3, likes = 4),
            hasMusic = true,
        )

        val KNOWN = Dates(
            favoriteAt = Instant.fromEpochMilliseconds(1_000L),
            dateFetch = Instant.fromEpochMilliseconds(2_000L),
            dateUpload = Instant.fromEpochMilliseconds(3_000L),
            startDate = TrackDate.Day(LocalDate(2026, 3, 1)),
            finishDate = TrackDate.Day(LocalDate(2026, 3, 4)),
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
