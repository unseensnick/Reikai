package reikai.data.backup

import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.data.backup.mangaRestorer
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupChapterTombstone
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupNovelChapter
import eu.kanade.tachiyomi.data.backup.models.BackupNovelHistory
import eu.kanade.tachiyomi.data.backup.models.BackupReadingSession
import eu.kanade.tachiyomi.data.backup.restore.restorers.NovelRestorer
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.chapter.ReleaseLedger
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.novel.NovelHistoryRepositoryImpl
import reikai.data.novel.NovelRepositoryImpl
import reikai.data.readinglog.ReadingLogRepositoryImpl
import reikai.data.readinglog.ReadingPaceRepositoryImpl
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.NoChapterNumberOverrides
import reikai.domain.chapter.NoChapterTombstoneRepository
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.chapter.NoVolumePicks
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.db.PassThroughTransactions
import reikai.domain.library.ContentType
import reikai.domain.library.FakeLibraryManualOrderRepository
import reikai.domain.library.StoredType
import reikai.domain.merge.RestoreMergeGroups
import reikai.domain.novel.local.NoLocalNovelLanguages
import reikai.domain.readinglog.UrlReadingSession
import reikai.domain.translate.noTranslationBackup
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.history.HistoryRepositoryImpl
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import kotlin.time.Instant

/**
 * A backup can carry one history entry per copy of a duplicated chapter (mihon 553762fae). Restore counts
 * them as one entry, the latest read and the total time, and never lowers what the device already has.
 * Runs each type's real restorer over real SQL.
 */
class RestoreHistoryConformanceTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database

    @BeforeEach
    fun setUp() = runTest {
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        database = DatabaseBindings.providesDatabase(driver)
    }

    @AfterEach
    fun tearDown() {
        driver.close()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `two copies of one chapter restore as one entry with the later read and the times added`(type: Type) =
        runTest {
            type.seed(driver, device = Stored(readAt = 50L, duration = 2L))

            type.restore(
                database,
                copies = listOf(Copy(readAt = 200L, duration = 4L), Copy(readAt = 100L, duration = 3L)),
            )

            type.history(database) shouldBe Stored(readAt = 200L, duration = 7L)
        }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a device that has read longer keeps its time and its later read`(type: Type) = runTest {
        type.seed(driver, device = Stored(readAt = 500L, duration = 10L))

        type.restore(database, copies = listOf(Copy(readAt = 100L, duration = 3L), Copy(readAt = 200L, duration = 4L)))

        type.history(database) shouldBe Stored(readAt = 500L, duration = 10L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `corrupt copies contribute no duration and preserve the latest read`(type: Type) = runTest {
        type.seed(driver, device = Stored(readAt = 50L, duration = 2L))

        type.restore(
            database,
            copies = listOf(Copy(100L, 4L), Copy(200L, Long.MAX_VALUE), Copy(300L, Long.MAX_VALUE), Copy(400L, -1L)),
        )

        type.history(database) shouldBe Stored(readAt = 400L, duration = 4L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `valid copy durations accumulate up to the per-chapter limit`(type: Type) = runTest {
        val limit = 100L * 366 * 24 * 60 * 60 * 1_000
        type.seed(driver, device = null)

        type.restore(database, copies = listOf(Copy(100L, limit - 1L), Copy(200L, 2L)))

        type.history(database) shouldBe Stored(readAt = 200L, duration = limit)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `restoring valid history repairs a corrupt duration already stored for that chapter`(type: Type) = runTest {
        type.seed(driver, device = Stored(readAt = 300L, duration = Long.MIN_VALUE))
        val copies = listOf(Copy(200L, 4L))

        type.restore(database, copies)
        type.restore(database, copies)

        type.history(database) shouldBe Stored(readAt = 300L, duration = 4L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `overall reading time ignores corrupt durations already stored`(type: Type) = runTest {
        type.seedLegacyHistory(driver, database)

        type.totalDuration(database) shouldBe 7L
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `per-series reading time ignores corrupt durations already stored`(type: Type) = runTest {
        type.seedLegacyHistory(driver, database)

        ReadingLogRepositoryImpl(database).readDurationByEntry(type.contentType).single().duration shouldBe 7L
    }

    @Test
    fun `a restored removed chapter keeps its read date without a corrupt duration`() {
        val row = BackupChapterTombstone("c", historyReadAt = 300L, historyDuration = Long.MAX_VALUE)
            .toChapterTombstone(maxProgress = 10_000L)

        row.historyReadAt shouldBe Instant.fromEpochMilliseconds(300L)
        row.historyDuration shouldBe 0L
    }

    // A backup writes 0 for history the user removed, which the database holds as no read time.
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a removed entry restored over a removed entry stays removed`(type: Type) = runTest {
        type.seed(driver, device = Stored(readAt = null, duration = 1L))

        type.restore(database, copies = listOf(Copy(readAt = 0L, duration = 5L)))

        type.history(database) shouldBe Stored(readAt = null, duration = 5L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a removed entry in the backup leaves the device's read time`(type: Type) = runTest {
        type.seed(driver, device = Stored(readAt = 300L, duration = 1L))

        type.restore(database, copies = listOf(Copy(readAt = 0L, duration = 5L)))

        type.history(database) shouldBe Stored(readAt = 300L, duration = 5L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a read in the backup restores over history the device removed`(type: Type) = runTest {
        type.seed(driver, device = Stored(readAt = null, duration = 1L))

        type.restore(database, copies = listOf(Copy(readAt = 300L, duration = 5L)))

        type.history(database) shouldBe Stored(readAt = 300L, duration = 5L)
    }

    /** Sessions re-link to the chapter by url, since the device's chapter ids are not the backup's. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `the backup's reading sessions restore onto the chapter with their url`(type: Type) = runTest {
        type.seed(driver, device = null)
        val session = BackupReadingSession(url = "c", endedAt = 1_000L, duration = 60_000L)

        type.restore(database, copies = emptyList(), sessions = listOf(session))

        ReadingLogRepositoryImpl(database).sessionsByUrl(type.contentType, listOf(1L)) shouldBe
            mapOf(1L to listOf(UrlReadingSession("c", Instant.fromEpochMilliseconds(1_000L), 60_000L)))
    }

    /** An older backup names no release, only the link the chapter had when it was made. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an older backup's sessions follow a chapter whose link was repaired since`(type: Type) = runTest {
        type.seed(driver, device = null)
        relink(type, chapter = 1L, to = "now")
        val session = BackupReadingSession(url = "c", endedAt = 1_000L, duration = 60_000L)

        type.restore(database, copies = emptyList(), sessions = listOf(session))

        ReadingLogRepositoryImpl(database).sessionsByUrl(type.contentType, listOf(1L)) shouldBe
            mapOf(1L to listOf(UrlReadingSession("now", Instant.fromEpochMilliseconds(1_000L), 60_000L)))
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an older backup's sessions are withheld from another chapter now at their link`(type: Type) = runTest {
        type.seed(driver, device = null)
        val _ = driver.execute(null, type.secondChapter, 0).await()
        relink(type, chapter = 1L, to = "now")
        relink(type, chapter = 2L, to = "c")
        val session = BackupReadingSession(url = "c", endedAt = 1_000L, duration = 60_000L)

        type.restore(database, copies = emptyList(), sessions = listOf(session))

        ReadingLogRepositoryImpl(database).sessionsByUrl(type.contentType, listOf(1L)) shouldBe emptyMap()
    }

    /** Moves [chapter] to the link [to], as a refresh that repairs it does. */
    private suspend fun relink(type: Type, chapter: Long, to: String) {
        val stored = StoredType.valueOf(type.contentType.name)
        val ledger = ReleaseLedger(database)
        val row = ledger.rows(stored, 1L).single { it.id == chapter }
        val _ = ledger.link(stored, row, to, null, "repair", 200L, false, false, null)
    }

    data class Copy(val readAt: Long, val duration: Long)

    /** [readAt] in epoch millis, null for history the user removed. */
    data class Stored(val readAt: Long?, val duration: Long)

    /** One series with one chapter at url "c", optionally already read on the device. */
    enum class Type {
        MANGA {
            override fun statements(device: Stored?) = listOfNotNull(
                "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, " +
                    "state_initialized, user_reader_flags, user_chapter_flags, " +
                    "state_cover_last_modified, user_favorite_at, remote_update_strategy, " +
                    "state_chapter_fetch_interval, user_notes, remote_memo) VALUES (1, 1, 'u', 'T', " +
                    "0, 0, 0, 0, 0, 0, 0, 0, '', '{}')",
                "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_scanlator, " +
                    "user_read, user_bookmark, user_last_page_read, remote_chapter_number, " +
                    "remote_order, state_date_fetch, remote_date_upload, remote_memo) VALUES (1, 1, " +
                    "'c', 'C', NULL, 1, 0, 0, 1.0, 0, 0, 0, '{}')",
                device?.let {
                    "INSERT INTO history(chapter_id, read_at, read_duration, manga_id) VALUES (1, ${it.readAt}, " +
                        "${it.duration}, (SELECT manga_id FROM chapter WHERE id = 1))"
                },
            )

            override val contentType = ContentType.MANGA

            override suspend fun restore(database: Database, copies: List<Copy>, sessions: List<BackupReadingSession>) {
                mangaRestorer(database, readingLog = ReadingLogRepositoryImpl(database)).restore(
                    listOf(
                        BackupManga(
                            source = 1L,
                            url = "u",
                            title = "T",
                            chapters = listOf(BackupChapter(url = "c", name = "C", read = true, chapterNumber = 1f)),
                            history = copies.map {
                                BackupHistory(url = "c", lastRead = it.readAt, readDuration = it.duration)
                            },
                            readingSessions = sessions,
                        ),
                    ),
                    emptyList(),
                )
            }

            override suspend fun history(database: Database) = database.historyQueries
                .getHistoryByMangaId(1L)
                .awaitAsOneOrNull()
                ?.let { Stored(it.read_at?.toEpochMilliseconds(), it.read_duration) }

            override val secondChapter =
                "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_scanlator, " +
                    "user_read, user_bookmark, user_last_page_read, remote_chapter_number, " +
                    "remote_order, state_date_fetch, remote_date_upload, remote_memo) VALUES (2, 1, " +
                    "'next', 'Next', NULL, 1, 0, 0, 2.0, 1, 0, 0, '{}')"

            override suspend fun writeSecondHistory(database: Database, readAt: Instant) {
                val _ = database.historyQueries.upsert(chapterId = 2L, readAt = readAt, readDuration = 7L)
            }

            override suspend fun totalDuration(database: Database) =
                HistoryRepositoryImpl(database).getTotalReadDuration()
        },
        NOVEL {
            override fun statements(device: Stored?) = listOfNotNull(
                "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, " +
                    "favorite_at) VALUES (1, 'src', 'u', 'T', 0, 0, 0, 0)",
                "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, last_text_progress, " +
                    "chapter_number, source_order, date_fetch, date_upload) VALUES (1, 1, 'c', 'C', 1, 0, 0, 1.0, " +
                    "0, 0, 0)",
                device?.let {
                    "INSERT INTO novel_history(chapter_id, last_read, time_read) VALUES (1, ${it.readAt}, " +
                        "${it.duration})"
                },
            )

            override val contentType = ContentType.NOVELS

            override suspend fun restore(database: Database, copies: List<Copy>, sessions: List<BackupReadingSession>) {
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
                    novelHistoryRepository = NovelHistoryRepositoryImpl(database),
                    chapterNumberOverrides = NoChapterNumberOverrides,
                    copyMarks = InMemoryChapterCopyMarks(),
                    localVolumes = NoLocalVolumes,
                    volumePicks = NoVolumePicks,
                    readingLog = ReadingLogRepositoryImpl(database),
                    readingPace = ReadingPaceRepositoryImpl(database),
                    localNovelLanguages = NoLocalNovelLanguages,
                ).restore(
                    BackupNovel(
                        source = "src",
                        url = "u",
                        title = "T",
                        chapters = listOf(BackupNovelChapter(url = "c", name = "C", read = true, chapterNumber = 1.0)),
                        history = copies.map {
                            BackupNovelHistory(url = "c", lastRead = it.readAt, readDuration = it.duration)
                        },
                        readingSessions = sessions,
                    ),
                    emptyList(),
                )
            }

            override suspend fun history(database: Database) =
                NovelHistoryRepositoryImpl(database).getHistoryByNovelId(1L).singleOrNull()
                    ?.let { Stored(it.readAt?.toEpochMilliseconds(), it.readDuration) }

            override val secondChapter =
                "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, last_text_progress, " +
                    "chapter_number, source_order, date_fetch, date_upload) " +
                    "VALUES (2, 1, 'next', 'Next', 1, 0, 0, 2.0, " +
                    "1, 0, 0)"

            override suspend fun writeSecondHistory(database: Database, readAt: Instant) {
                val _ = database.novel_historyQueries.upsert(chapterId = 2L, readAt = readAt, timeRead = 7L)
            }

            override suspend fun totalDuration(database: Database) =
                NovelHistoryRepositoryImpl(database).getTotalReadDuration()
        },
        ;

        abstract fun statements(device: Stored?): List<String>

        abstract val contentType: ContentType

        abstract suspend fun restore(
            database: Database,
            copies: List<Copy>,
            sessions: List<BackupReadingSession> = emptyList(),
        )

        abstract suspend fun history(database: Database): Stored?

        abstract val secondChapter: String
        abstract suspend fun writeSecondHistory(database: Database, readAt: Instant)
        abstract suspend fun totalDuration(database: Database): Long

        suspend fun seedLegacyHistory(driver: JdbcSqliteDriver, database: Database) {
            seed(driver, Stored(readAt = 100L, duration = Long.MAX_VALUE))
            val _ = driver.execute(null, secondChapter, 0).await()
            writeSecondHistory(database, Instant.fromEpochMilliseconds(200L))
        }

        suspend fun seed(driver: JdbcSqliteDriver, device: Stored?) =
            statements(device).forEach { driver.execute(null, it, 0).await() }
    }
}
