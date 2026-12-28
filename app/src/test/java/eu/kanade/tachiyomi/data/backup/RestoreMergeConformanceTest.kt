package eu.kanade.tachiyomi.data.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupNovelCategory
import eu.kanade.tachiyomi.data.backup.models.BackupNovelChapter
import eu.kanade.tachiyomi.data.backup.models.BackupNovelTracking
import eu.kanade.tachiyomi.data.backup.models.BackupTracking
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.NovelRestorer
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import reikai.data.backup.ReleaseBackupStore
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.novel.NovelRepositoryImpl
import reikai.data.readinglog.ReadingPaceRepositoryImpl
import reikai.domain.category.CategoryContentType
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.NoChapterNumberOverrides
import reikai.domain.chapter.NoChapterTombstoneRepository
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.chapter.NoVolumePicks
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.db.PassThroughTransactions
import reikai.domain.library.FakeLibraryManualOrderRepository
import reikai.domain.merge.RestoreMergeGroups
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.NovelTrackRepository
import reikai.domain.novel.local.NoLocalNovelLanguages
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelTrack
import reikai.domain.readinglog.NoReadingLog
import reikai.domain.readinglog.NoReadingPace
import reikai.domain.translate.noTranslationBackup
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.domain.category.model.NewCategory
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.model.Track
import kotlin.time.Instant

/**
 * Restoring over a series the device already has merges the two copies by the same rules for both
 * content types: the device's details win unless only the backup ever fetched them, the earlier library
 * date survives, a chapter keeps read and bookmark from either side and
 * the further progress, and a bound track keeps the device's row, remote link included, taking only a
 * further chapter read. Runs each type's real restorer over one series and one chapter or track; the
 * manga side over real SQL, since its rules live in the restore repository.
 */
class RestoreMergeConformanceTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("restorers")
    fun `an initialized device keeps its details over an initialized backup`(restorer: MergeRestorer) = runTest {
        restorer.details(deviceInitialized = true, backupInitialized = true) shouldBe SeriesDetails.DEVICE
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restorers")
    fun `an initialized backup fills in a device that never fetched its details`(restorer: MergeRestorer) = runTest {
        restorer.details(deviceInitialized = false, backupInitialized = true) shouldBe SeriesDetails.BACKUP
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restorers")
    fun `an uninitialized backup never replaces the device's details`(restorer: MergeRestorer) = runTest {
        restorer.details(deviceInitialized = false, backupInitialized = false) shouldBe SeriesDetails.DEVICE
    }

    // Novels only: a manga keeps no page count.
    @ParameterizedTest(name = "device initialized {0}")
    @CsvSource("false, 12", "true, 1")
    fun `a novel's page count comes with the details the backup fills in`(deviceInitialized: Boolean, pages: Long) =
        runTest {
            NovelMergeRestorer().totalPages(deviceInitialized, backupInitialized = true) shouldBe pages
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restorers")
    fun `the device's earlier library date survives a later backup`(restorer: MergeRestorer) = runTest {
        restorer.addedAt(device = 200, backup = 500) shouldBe 200
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restorers")
    fun `the backup's earlier library date replaces the device's later one`(restorer: MergeRestorer) = runTest {
        restorer.addedAt(device = 500, backup = 200) shouldBe 200
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restorers")
    fun `an unset library date never wins`(restorer: MergeRestorer) = runTest {
        restorer.addedAt(device = 300, backup = 0) shouldBe 300
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restorers")
    fun `a backup holding two copies of one chapter restores it once, with both copies' state`(
        restorer: MergeRestorer,
    ) = runTest {
        restorer.chapterCopies(
            ChapterState(read = true, progress = 5),
            ChapterState(bookmark = true, progress = 9),
        ) shouldBe listOf(ChapterState(read = true, bookmark = true, progress = 9))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restorers")
    fun `a backup behind the device does not rewind a chapter's progress`(restorer: MergeRestorer) = runTest {
        restorer.chapter(device = ChapterState(progress = 30), backup = ChapterState(progress = 10)) shouldBe
            ChapterState(progress = 30)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restorers")
    fun `a backup ahead of the device carries its chapter progress`(restorer: MergeRestorer) = runTest {
        restorer.chapter(device = ChapterState(progress = 10), backup = ChapterState(progress = 30)) shouldBe
            ChapterState(progress = 30)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restorers")
    fun `read and bookmark on the device survive a backup without them`(restorer: MergeRestorer) = runTest {
        restorer.chapter(
            device = ChapterState(read = true, bookmark = true, progress = 5),
            backup = ChapterState(progress = 1),
        ) shouldBe ChapterState(read = true, bookmark = true, progress = 5)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restorers")
    fun `read and bookmark in the backup reach the device`(restorer: MergeRestorer) = runTest {
        restorer.chapter(
            device = ChapterState(progress = 5),
            backup = ChapterState(read = true, bookmark = true, progress = 1),
        ) shouldBe ChapterState(read = true, bookmark = true, progress = 5)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restorers")
    fun `a bound track keeps the device's row, remote link included, and takes the further chapter`(
        restorer: MergeRestorer,
    ) = runTest {
        restorer.track(
            device = TrackState(remoteId = 1, libraryId = 1, status = COMPLETED, score = 9.0, lastChapterRead = 5.0),
            backup = TrackState(remoteId = 2, libraryId = 2, status = READING, score = 0.0, lastChapterRead = 8.0),
        ) shouldBe TrackState(remoteId = 1, libraryId = 1, status = COMPLETED, score = 9.0, lastChapterRead = 8.0)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restorers")
    fun `a backup track behind the device writes nothing`(restorer: MergeRestorer) = runTest {
        restorer.track(
            device = TrackState(remoteId = 1, libraryId = 1, status = COMPLETED, score = 9.0, lastChapterRead = 8.0),
            backup = TrackState(remoteId = 2, libraryId = 2, status = READING, score = 0.0, lastChapterRead = 5.0),
        ) shouldBe null
    }

    // A length only differs when the chapter changed since the backup; neither side can tell which is current.
    @ParameterizedTest(name = "{0}: device {1}, backup {2}")
    @MethodSource("lengths")
    fun `a chapter keeps the larger of its two lengths`(restorer: MergeRestorer, device: Long, backup: Long) = runTest {
        restorer.length(device, backup) shouldBe 40L
    }

    @ParameterizedTest(name = "{0}: in library {1}, keep {2}")
    @MethodSource("placements")
    fun `a series keeps its own categories only in the library and with keeping asked for`(
        restorer: MergeRestorer,
        deviceFavorite: Boolean,
        keepLibraryCategories: Boolean,
        filedUnder: String,
    ) = runTest {
        restorer.categories(deviceFavorite, keepLibraryCategories) shouldBe listOf(filedUnder)
    }

    companion object {
        const val DEVICE_ID = 10L
        const val TRACKER_ID = 3L
        const val READING = 1L
        const val COMPLETED = 2L

        @JvmStatic
        fun restorers() = listOf(MangaMergeRestorer(), NovelMergeRestorer())

        @JvmStatic
        fun lengths() = restorers().flatMap { restorer ->
            listOf(Arguments.of(restorer, 40L, 25L), Arguments.of(restorer, 25L, 40L))
        }

        @JvmStatic
        fun placements() = restorers().flatMap { restorer ->
            listOf(
                Arguments.of(restorer, true, true, "Device"),
                Arguments.of(restorer, true, false, "Backup"),
                Arguments.of(restorer, false, true, "Backup"),
            )
        }
    }
}

/** Every detail a restore takes from one side, each set apart on the two sides. */
data class SeriesDetails(
    val title: String,
    val author: String?,
    val artist: String?,
    val description: String?,
    val genre: List<String>?,
    val status: Long,
    val thumbnailUrl: String?,
    val updateStrategy: UpdateStrategy,
) {
    companion object {
        val DEVICE = SeriesDetails("dT", "dAu", "dAr", "dD", listOf("dG"), 1, "dC", UpdateStrategy.ALWAYS_UPDATE)
        val BACKUP = SeriesDetails("bT", "bAu", "bAr", "bD", listOf("bG"), 2, "bC", UpdateStrategy.ONLY_FETCH_ONCE)
    }
}

data class ChapterState(val read: Boolean = false, val bookmark: Boolean = false, val progress: Long = 0)

data class TrackState(
    val remoteId: Long,
    val libraryId: Long?,
    val status: Long,
    val score: Double,
    val lastChapterRead: Double,
)

/** One type's restore of a single series already on the device under [RestoreMergeConformanceTest.DEVICE_ID]. */
interface MergeRestorer {

    /** Restores a series of [SeriesDetails.BACKUP] over one of [SeriesDetails.DEVICE], returning the details kept. */
    suspend fun details(deviceInitialized: Boolean, backupInitialized: Boolean): SeriesDetails?

    /** Restores a series added at [backup] over one added at [device], returning the date kept. */
    suspend fun addedAt(device: Long, backup: Long): Long?

    /** Restores one chapter over the device's copy, returning the device's state afterwards. */
    suspend fun chapter(device: ChapterState, backup: ChapterState): ChapterState

    /** Restores a backup listing [copies] of one chapter the device lacks, returning what was stored. */
    suspend fun chapterCopies(vararg copies: ChapterState): List<ChapterState>

    /** Restores one track over the device's track on the same tracker, returning the device's row afterwards. */
    suspend fun track(device: TrackState, backup: TrackState): TrackState?

    /** Restores one chapter of [backup] length over the device's of [device] length, returning the length kept. */
    suspend fun length(device: Long, backup: Long): Long

    /**
     * Restores a series filed under a backup category named Backup over the device's copy filed under
     * Device, returning the names it is filed under afterwards.
     */
    suspend fun categories(deviceFavorite: Boolean, keepLibraryCategories: Boolean): List<String>
}

class MangaMergeRestorer : MergeRestorer {

    override fun toString() = "manga"

    private val deviceManga = Manga.create().copy(url = "u", source = 1L, title = "T")

    override suspend fun details(deviceInitialized: Boolean, backupInitialized: Boolean): SeriesDetails? {
        val (dT, dAu, dAr, dD, dG, dS, dC, dU) = SeriesDetails.DEVICE
        val (bT, bAu, bAr, bD, bG, bS, bC, bU) = SeriesDetails.BACKUP
        val stored = restoreOver(
            deviceManga.copy(
                title = dT, author = dAu, artist = dAr, description = dD, genre = dG, status = dS,
                thumbnailUrl = dC, updateStrategy = dU, initialized = deviceInitialized,
            ),
            BackupManga(
                source = 1L, url = "u", title = bT, author = bAu, artist = bAr, description = bD, genre = bG!!,
                status = bS.toInt(), thumbnailUrl = bC, updateStrategy = bU, initialized = backupInitialized,
            ),
        )
        return with(stored) {
            SeriesDetails(title, author, artist, description, genre, status, thumbnailUrl, updateStrategy)
        }
    }

    override suspend fun addedAt(device: Long, backup: Long): Long? = restoreOver(
        deviceManga.copy(favoriteAt = Instant.fromEpochMilliseconds(device)),
        BackupManga(source = 1L, url = "u", favorite = true, dateAdded = backup),
    ).favoriteAt?.toEpochMilliseconds()

    /** Restores [backup] over the device's [dbManga], returning the series as stored after. */
    private suspend fun restoreOver(dbManga: Manga, backup: BackupManga): Manga =
        MangaRestoreHarness.create().use { harness ->
            val id = harness.insert(dbManga)
            harness.restorer().restore(listOf(backup), emptyList())
            harness.mangas.getMangaById(id)
        }

    override suspend fun chapterCopies(vararg copies: ChapterState): List<ChapterState> =
        MangaRestoreHarness.create().use { harness ->
            val id = harness.insert(deviceManga)
            val backupChapters = copies.map {
                BackupChapter(url = "c", name = "C", read = it.read, bookmark = it.bookmark, lastPageRead = it.progress)
            }
            harness.restorer().restore(
                listOf(BackupManga(source = 1L, url = "u", chapters = backupChapters)),
                emptyList(),
            )
            harness.chapters.getChapterByMangaId(id).map {
                ChapterState(it.read, it.bookmark, it.lastPageRead.toLong())
            }
        }

    override suspend fun chapter(device: ChapterState, backup: ChapterState): ChapterState =
        MangaRestoreHarness.create().use { harness ->
            val id = harness.insert(deviceManga)
            harness.insert(
                Chapter.create().copy(
                    mangaId = id,
                    url = "c",
                    name = "C",
                    read = device.read,
                    bookmark = device.bookmark,
                    lastPageRead = device.progress.toInt(),
                ),
            )
            val backupChapter = BackupChapter(
                url = "c",
                name = "C",
                read = backup.read,
                bookmark = backup.bookmark,
                lastPageRead = backup.progress,
            )
            harness.restorer().restore(
                listOf(BackupManga(source = 1L, url = "u", chapters = listOf(backupChapter))),
                emptyList(),
            )
            val stored = harness.chapters.getChapterByMangaId(id).single()
            ChapterState(stored.read, stored.bookmark, stored.lastPageRead.toLong())
        }

    override suspend fun categories(deviceFavorite: Boolean, keepLibraryCategories: Boolean): List<String> =
        MangaRestoreHarness.create().use { harness ->
            listOf("Device", "Backup").forEach { harness.categories.insert(NewCategory(name = it, flags = 0)) }
            val addedAt = Instant.fromEpochMilliseconds(1).takeIf { deviceFavorite }
            val id = harness.insert(deviceManga.copy(favoriteAt = addedAt))
            val deviceCategory = harness.categories.getUnfiltered().single { it.name == "Device" }
            harness.mangas.setMangaCategories(id, listOf(deviceCategory.id))
            harness.restorer().restore(
                listOf(BackupManga(source = 1L, url = "u", favorite = true, categories = listOf(2L))),
                listOf(BackupCategory(name = "Backup", order = 2)),
                keepLibraryCategories,
            )
            harness.categories.getCategoriesByMangaId(id).map { it.name }
        }

    override suspend fun length(device: Long, backup: Long): Long = MangaRestoreHarness.create().use { harness ->
        val id = harness.insert(deviceManga)
        // Every other field matches the backup's, so the restore cannot tell the two apart but for the length.
        harness.insert(
            Chapter.create().copy(mangaId = id, url = "c", name = "C", chapterNumber = 0.0, pageCount = device.toInt()),
        )
        val backupChapter = BackupChapter(url = "c", name = "C", pageCount = backup)
        harness.restorer().restore(
            listOf(BackupManga(source = 1L, url = "u", chapters = listOf(backupChapter))),
            emptyList(),
        )
        harness.chapters.getChapterByMangaId(id).single().pageCount.toLong()
    }

    override suspend fun track(device: TrackState, backup: TrackState): TrackState? =
        MangaRestoreHarness.create().use { harness ->
            val id = harness.insert(deviceManga)
            harness.tracks.upsert(
                Track(
                    id = 0,
                    mangaId = id,
                    trackerId = RestoreMergeConformanceTest.TRACKER_ID,
                    remoteId = device.remoteId,
                    libraryId = device.libraryId,
                    title = "T",
                    lastChapterRead = device.lastChapterRead,
                    totalChapters = 0,
                    status = device.status,
                    score = device.score,
                    remoteUrl = "",
                    startDate = null,
                    finishDate = null,
                    private = false,
                ),
            )
            val before = harness.tracks.getTracksByMangaId(id).single()
            val backupTrack = BackupTracking(
                syncId = RestoreMergeConformanceTest.TRACKER_ID.toInt(),
                libraryId = backup.libraryId!!,
                title = "T",
                lastChapterRead = backup.lastChapterRead.toFloat(),
                score = backup.score.toFloat(),
                status = backup.status.toInt(),
                mediaId = backup.remoteId,
            )
            harness.restorer().restore(
                listOf(BackupManga(source = 1L, url = "u", tracking = listOf(backupTrack))),
                emptyList(),
            )
            // Null when the row was left as it was, as the novel side reports a restore that wrote nothing.
            harness.tracks.getTracksByMangaId(id).single().takeIf { it != before }
                ?.let { TrackState(it.remoteId, it.libraryId, it.status, it.score, it.lastChapterRead) }
        }
}

class NovelMergeRestorer : MergeRestorer {

    override fun toString() = "novel"

    private val deviceNovel = Novel.create().copy(id = RestoreMergeConformanceTest.DEVICE_ID, url = "u", source = "s")

    override suspend fun details(deviceInitialized: Boolean, backupInitialized: Boolean): SeriesDetails? {
        val (dT, dAu, dAr, dD, dG, dS, dC, dU) = SeriesDetails.DEVICE
        val (bT, bAu, bAr, bD, bG, bS, bC, bU) = SeriesDetails.BACKUP
        val written = restoreOver(
            deviceNovel.copy(
                title = dT, author = dAu, artist = dAr, description = dD, genre = dG, status = dS,
                thumbnailUrl = dC, updateStrategy = dU, initialized = deviceInitialized,
            ),
            BackupNovel(
                source = "s", url = "u", title = bT, author = bAu, artist = bAr, description = bD, genre = bG!!,
                status = bS, thumbnailUrl = bC, updateStrategy = bU, initialized = backupInitialized,
            ),
        )
        return written?.run {
            SeriesDetails(title, author, artist, description, genre, status, thumbnailUrl, updateStrategy)
        }
    }

    override suspend fun addedAt(device: Long, backup: Long): Long? = restoreOver(
        deviceNovel.copy(favoriteAt = Instant.fromEpochMilliseconds(device)),
        BackupNovel(source = "s", url = "u", favorite = true, dateAdded = backup),
    )?.favoriteAt?.toEpochMilliseconds()

    // A novel's page count is one of its details, so it comes from the side the details do.
    suspend fun totalPages(deviceInitialized: Boolean, backupInitialized: Boolean): Long? = restoreOver(
        deviceNovel.copy(totalPages = 1, initialized = deviceInitialized),
        BackupNovel(source = "s", url = "u", totalPages = 12, initialized = backupInitialized),
    )?.totalPages

    /** Restores [backup] over [dbNovel], returning the novel as written. */
    private suspend fun restoreOver(dbNovel: Novel, backup: BackupNovel): Novel? {
        var written: Novel? = null
        val novels = novels(dbNovel) {
            coEvery { update(any<Novel>()) } coAnswers {
                written = firstArg()
                true
            }
        }
        MangaRestoreHarness.create().use { harness ->
            restorer(harness.database, novels).restore(backup, emptyList())
        }
        return written
    }

    override suspend fun chapter(device: ChapterState, backup: ChapterState): ChapterState {
        var result = device
        val dbChapter = NovelChapter(
            id = 1,
            novelId = RestoreMergeConformanceTest.DEVICE_ID,
            url = "c",
            name = "C",
            read = device.read,
            bookmark = device.bookmark,
            lastTextProgress = device.progress,
            chapterNumber = 0.0,
            sourceOrder = 0,
            dateFetch = Instant.fromEpochMilliseconds(0),
            dateUpload = null,
            page = "",
        )
        val chapters = mockk<NovelChapterRepository>(relaxed = true) {
            coEvery { getByNovelId(RestoreMergeConformanceTest.DEVICE_ID) } returns listOf(dbChapter)
            coEvery { update(any()) } coAnswers {
                val chapter = firstArg<NovelChapter>()
                result = ChapterState(chapter.read, chapter.bookmark, chapter.lastTextProgress)
                true
            }
        }
        val backupChapter = BackupNovelChapter(
            url = "c",
            name = "C",
            read = backup.read,
            bookmark = backup.bookmark,
            lastTextProgress = backup.progress,
        )
        MangaRestoreHarness.create().use { harness ->
            restorer(harness.database, novels(deviceNovel), chapters = chapters)
                .restore(BackupNovel(source = "s", url = "u", chapters = listOf(backupChapter)), emptyList())
        }
        return result
    }

    override suspend fun chapterCopies(vararg copies: ChapterState): List<ChapterState> {
        val stored = mutableListOf<ChapterState>()
        val chapters = mockk<NovelChapterRepository>(relaxed = true) {
            coEvery { getByNovelId(RestoreMergeConformanceTest.DEVICE_ID) } returns emptyList()
            coEvery { insert(any()) } coAnswers {
                val chapter = firstArg<NovelChapter>()
                stored += ChapterState(chapter.read, chapter.bookmark, chapter.lastTextProgress)
                stored.size.toLong()
            }
        }
        val backupChapters = copies.map {
            BackupNovelChapter(
                url = "c",
                name = "C",
                read = it.read,
                bookmark = it.bookmark,
                lastTextProgress = it.progress,
            )
        }
        MangaRestoreHarness.create().use { harness ->
            restorer(harness.database, novels(deviceNovel), chapters = chapters)
                .restore(BackupNovel(source = "s", url = "u", chapters = backupChapters), emptyList())
        }
        return stored
    }

    override suspend fun track(device: TrackState, backup: TrackState): TrackState? {
        var result: TrackState? = null
        val dbTrack = NovelTrack(
            id = 1,
            novelId = RestoreMergeConformanceTest.DEVICE_ID,
            trackerId = RestoreMergeConformanceTest.TRACKER_ID,
            remoteId = device.remoteId,
            libraryId = device.libraryId,
            title = "T",
            lastChapterRead = device.lastChapterRead,
            totalChapters = 0,
            status = device.status,
            score = device.score,
            remoteUrl = "",
            startDate = null,
            finishDate = null,
            private = false,
        )
        val tracks = mockk<NovelTrackRepository>(relaxed = true) {
            coEvery { getTracksByNovelId(RestoreMergeConformanceTest.DEVICE_ID) } returns listOf(dbTrack)
            coEvery { upsert(any()) } coAnswers {
                val track = firstArg<NovelTrack>()
                result = TrackState(track.remoteId, track.libraryId, track.status, track.score, track.lastChapterRead)
                true
            }
        }
        val backupTrack = BackupNovelTracking(
            trackerId = RestoreMergeConformanceTest.TRACKER_ID,
            remoteId = backup.remoteId,
            libraryId = backup.libraryId,
            title = "T",
            lastChapterRead = backup.lastChapterRead,
            status = backup.status,
            score = backup.score,
        )
        MangaRestoreHarness.create().use { harness ->
            restorer(harness.database, novels(deviceNovel), tracks = tracks)
                .restore(BackupNovel(source = "s", url = "u", tracking = listOf(backupTrack)), emptyList())
        }
        return result
    }

    /** Over real SQL, since the novel side's rule lives in the word-count upsert. */
    override suspend fun length(device: Long, backup: Long): Long {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        return try {
            Database.Schema.create(driver).await()
            val database = DatabaseBindings.providesDatabase(driver)
            listOf(
                "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                    "VALUES (1, 's', 'u', 'T', 0, 0, 0, 0)",
                "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, chapter_number, " +
                    "source_order, date_fetch, date_upload) VALUES (10, 1, 'c', 'C', 0, 0, 1, 0, 0, 0)",
                "INSERT INTO novel_chapter_words(chapter_id, words) VALUES (10, $device)",
            ).forEach { driver.execute(null, it, 0).await() }
            val pace = ReadingPaceRepositoryImpl(database)
            NovelRestorer(
                tombstones = NoChapterTombstoneRepository,
                characters = FakeCharacterRepository(),
                translationBackup = noTranslationBackup(),
                manualOrder = FakeLibraryManualOrderRepository(),
                novelRepository = NovelRepositoryImpl(database),
                novelChapterRepository = NovelChapterRepositoryImpl(database),
                categoryRepository = mockk(relaxed = true),
                novelTrackRepository = mockk(relaxed = true),
                restoreMergeGroups = RestoreMergeGroups(
                    mockk(relaxed = true),
                    PassThroughTransactions,
                    mockk(relaxed = true),
                    mockk(relaxed = true),
                ),
                setCustomNovelInfo = mockk(relaxed = true),
                releases = ReleaseBackupStore(database),
                novelHistoryRepository = mockk(relaxed = true),
                chapterNumberOverrides = NoChapterNumberOverrides,
                copyMarks = InMemoryChapterCopyMarks(),
                localVolumes = NoLocalVolumes,
                volumePicks = NoVolumePicks,
                readingLog = NoReadingLog,
                readingPace = pace,
                localNovelLanguages = NoLocalNovelLanguages,
            ).restore(
                BackupNovel(
                    source = "s",
                    url = "u",
                    chapters = listOf(BackupNovelChapter(url = "c", name = "C", words = backup)),
                ),
                emptyList(),
            )
            pace.novelChapterPace(listOf(1L)).single().words
        } finally {
            driver.close()
        }
    }

    override suspend fun categories(deviceFavorite: Boolean, keepLibraryCategories: Boolean): List<String> =
        MangaRestoreHarness.create().use { harness ->
            listOf("Device", "Backup").forEach {
                harness.categories.insert(NewCategory(name = it, flags = 0, contentType = CategoryContentType.NOVEL))
            }
            val names = harness.categories.getUnfiltered().associate { it.id to it.name }
            var filed = listOf("Device")
            val addedAt = Instant.fromEpochMilliseconds(1).takeIf { deviceFavorite }
            val novels = novels(deviceNovel.copy(favoriteAt = addedAt)) {
                coEvery { setCategories(any(), any()) } answers { filed = secondArg<List<Long>>().map(names::getValue) }
            }
            harness.novelCategoryRestorer(novels = novels).restore(
                BackupNovel(source = "s", url = "u", favorite = true, categories = listOf(2L)),
                listOf(BackupNovelCategory(name = "Backup", order = 2)),
                keepLibraryCategories,
            )
            filed
        }

    private fun novels(dbNovel: Novel, block: NovelRepository.() -> Unit = {}) =
        mockk<NovelRepository>(relaxed = true) {
            coEvery { getByUrlAndSource("u", "s") } returns dbNovel
            coEvery { getById(RestoreMergeConformanceTest.DEVICE_ID) } returns null
            coEvery { update(any<Novel>()) } returns true
            block()
        }

    private fun restorer(
        database: Database,
        novels: NovelRepository,
        chapters: NovelChapterRepository = mockk(relaxed = true),
        tracks: NovelTrackRepository = mockk(relaxed = true),
    ) = NovelRestorer(
        tombstones = NoChapterTombstoneRepository,
        characters = FakeCharacterRepository(),
        translationBackup = noTranslationBackup(),
        manualOrder = FakeLibraryManualOrderRepository(),
        novelRepository = novels,
        novelChapterRepository = chapters,
        categoryRepository = mockk(relaxed = true),
        novelTrackRepository = tracks,
        restoreMergeGroups = RestoreMergeGroups(
            mockk(relaxed = true),
            PassThroughTransactions,
            mockk(relaxed = true),
            mockk(relaxed = true),
        ),
        setCustomNovelInfo = mockk(relaxed = true),
        releases = ReleaseBackupStore(database),
        novelHistoryRepository = mockk(relaxed = true),
        chapterNumberOverrides = NoChapterNumberOverrides,
        copyMarks = InMemoryChapterCopyMarks(),
        localVolumes = NoLocalVolumes,
        volumePicks = NoVolumePicks,
        readingLog = NoReadingLog,
        readingPace = NoReadingPace,
        localNovelLanguages = NoLocalNovelLanguages,
    )
}
