package reikai.data.readinglog

import app.cash.sqldelight.Query
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.chapter.ChapterTombstoneRepositoryImpl
import reikai.data.novel.NovelHistoryRepositoryImpl
import reikai.domain.chapter.Revival
import reikai.domain.library.ContentType
import reikai.domain.library.StoredType
import reikai.domain.library.contentType
import reikai.domain.readinglog.EntryReadDuration
import reikai.domain.readinglog.UrlReadingSession
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.history.HistoryRepositoryImpl
import kotlin.time.Instant

/** The reading log's rules, run over both content types since each has its own table and clear path. */
class ReadingLogRepositoryTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database
    private lateinit var log: ReadingLogRepositoryImpl

    @BeforeEach
    fun setUp() {
        runTest {
            driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
            Database.Schema.create(driver).await()
            database = DatabaseBindings.providesDatabase(driver)
            log = ReadingLogRepositoryImpl(database)
        }
    }

    @AfterEach
    fun tearDown() {
        driver.close()
    }

    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `a session is recorded`(type: ContentType) = runTest {
        log.record(type, chapterId = 1L, endedAt = Instant.fromEpochMilliseconds(1_000L), duration = 60_000L)

        sessionCount(type) shouldBe 1L
    }

    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `a session that spent no time is dropped`(type: ContentType) = runTest {
        log.record(type, chapterId = 1L, endedAt = Instant.fromEpochMilliseconds(1_000L), duration = 0L)

        sessionCount(type) shouldBe 0L
    }

    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `the same session recorded twice is stored once`(type: ContentType) = runTest {
        repeat(2) {
            log.record(type, chapterId = 1L, endedAt = Instant.fromEpochMilliseconds(1_000L), duration = 60_000L)
        }

        sessionCount(type) shouldBe 1L
    }

    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `clearing history drops pending sessions only for the cleared type`(type: ContentType) = runTest {
        val other = if (type == ContentType.MANGA) ContentType.NOVELS else ContentType.MANGA
        listOf(type, other).forEach { log.record(it, 1L, Instant.fromEpochMilliseconds(1_000L), 60_000L) }

        val manga = HistoryRepositoryImpl(database)
        val novels = NovelHistoryRepositoryImpl(database)
        val pendingManga = manga.activity.current
        val pendingNovel = novels.activity.current

        when (type) {
            ContentType.MANGA -> manga.deleteAllHistory()
            else -> novels.deleteAllNovelHistory()
        } shouldBe true

        val at = Instant.fromEpochMilliseconds(2_000L)
        pendingManga.write { log.record(ContentType.MANGA, 1L, at, 60_000L) }
        pendingNovel.write { log.record(ContentType.NOVELS, 1L, at, 60_000L) }
        sessionCount(type) shouldBe 0L
        sessionCount(other) shouldBe 2L
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `clearing history keeps a missing chapter's progress but no activity for backup or return`(type: StoredType) =
        runTest {
            val other = StoredType.entries.single { it != type }
            exec("PRAGMA foreign_keys = ON")
            removeLocalChapter(type)
            removeLocalChapter(other)
            val untouched = savedChapter(other)

            clearHistory(type) shouldBe true

            val saved = savedChapter(type)
            saved.historyReadAt shouldBe null
            saved.historyDuration shouldBe null
            saved.sessions.isEmpty() shouldBe true
            saved.listenedMs shouldBe when (type) {
                StoredType.MANGA -> null
                StoredType.NOVELS -> 0L
            }
            savedChapter(other) shouldBe untouched
            returnChapter(type)
            checkProgress(type)
            historyCount(type) shouldBe 0L
            sessionCount(type.contentType) shouldBe 0L
            historyCount(other) shouldBe 1L
            sessionCount(other.contentType) shouldBe 1L
        }

    /** The user removed the series' history, so a file put back later must not bring its row back into view. */
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `removing a series' history hides what is kept for its missing chapters`(type: StoredType) = runTest {
        exec("PRAGMA foreign_keys = ON")
        removeLocalChapter(type)

        when (type) {
            StoredType.MANGA -> HistoryRepositoryImpl(database).resetHistoryByMangaId(1L)
            StoredType.NOVELS -> NovelHistoryRepositoryImpl(database).resetNovelHistoryByNovelId(1L)
        }

        savedChapter(type).historyReadAt shouldBe null
        savedChapter(type).historyDuration shouldBe 60_000L
        returnChapter(type)
        val shownAt = if (type == StoredType.MANGA) "read_at" else "last_read"
        count("${historyTable(type)} WHERE $shownAt IS NOT NULL") shouldBe 0L
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `clearing history after a chapter returns clears its activity too`(type: StoredType) = runTest {
        exec("PRAGMA foreign_keys = ON")
        removeLocalChapter(type)
        returnChapter(type)
        historyCount(type) shouldBe 2L
        sessionCount(type.contentType) shouldBe 2L

        clearHistory(type) shouldBe true

        checkProgress(type)
        historyCount(type) shouldBe 0L
        sessionCount(type.contentType) shouldBe 0L
    }

    // Let refresh restore a chapter at the first observable commit. Split writes would let the
    // saved history return after deleting the live rows but before clearing the missing ones.
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a chapter returning as soon as history changes cannot revive cleared activity`(type: StoredType) = runTest {
        exec("PRAGMA foreign_keys = ON")
        removeLocalChapter(type)
        val table = historyTable(type)
        lateinit var onCommit: Query.Listener
        onCommit = Query.Listener {
            driver.removeListener(table, listener = onCommit)
            launch(start = CoroutineStart.UNDISPATCHED) { returnChapter(type) }
        }
        driver.addListener(table, listener = onCommit)

        clearHistory(type) shouldBe true

        checkProgress(type)
        historyCount(type) shouldBe 0L
        sessionCount(type.contentType) shouldBe 0L
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a failed clear rolls back live and saved history together`(type: StoredType) = runTest {
        exec("PRAGMA foreign_keys = ON")
        removeLocalChapter(type)
        val saved = savedChapter(type)
        val sessions = when (type) {
            StoredType.MANGA -> "manga_chapter_tombstone_session"
            StoredType.NOVELS -> "novel_chapter_tombstone_session"
        }
        exec("CREATE TRIGGER fail_clear BEFORE DELETE ON $sessions BEGIN SELECT RAISE(ABORT, 'test'); END")

        clearHistory(type) shouldBe false

        savedChapter(type) shouldBe saved
        historyCount(type) shouldBe 1L
        sessionCount(type.contentType) shouldBe 1L
        count("novel_chapter_words WHERE listened_ms = 5000") shouldBe when (type) {
            StoredType.MANGA -> 0L
            StoredType.NOVELS -> 1L
        }
    }

    @Test
    fun `clearing saved listening without history leaves uncounted novel chapters uncounted`() = runTest {
        val type = StoredType.NOVELS
        exec("PRAGMA foreign_keys = ON")
        entry(type.contentType, id = 1L, title = "Local")
        chapter(type.contentType, id = 1L, entryId = 1L, url = "/uncounted")
        chapter(type.contentType, id = 2L, entryId = 1L, url = "/listened")
        history(type.contentType, entryId = 1L, chapterId = 1L, duration = 100L, readAt = null)
        exec("INSERT INTO novel_chapter_words(chapter_id, words, listened_ms) VALUES (2, 50, 5000)")
        val removed = ChapterTombstoneRepositoryImpl(database)
        removed.capturing(type, 1L, listOf(1L, 2L), emptyList()) {
            exec("DELETE FROM novel_chapters WHERE novel_id = 1")
        }

        clearHistory(type) shouldBe true

        val saved = removed.getByOwners(type, listOf(1L)).getValue(1L).associateBy { it.url }
        saved.getValue("/uncounted").historyDuration shouldBe null
        saved.getValue("/uncounted").listenedMs shouldBe null
        saved.getValue("/listened").listenedMs shouldBe 0L
        saved.getValue("/listened").length shouldBe 50L
    }

    private suspend fun clearHistory(type: StoredType) = when (type) {
        StoredType.MANGA -> HistoryRepositoryImpl(database).deleteAllHistory()
        StoredType.NOVELS -> NovelHistoryRepositoryImpl(database).deleteAllNovelHistory()
    }

    private suspend fun removeLocalChapter(type: StoredType) {
        val content = type.contentType
        entry(content, id = 1L, title = "Local")
        chapter(content, id = 1L, entryId = 1L, url = "/missing")
        chapter(content, id = 2L, entryId = 1L, url = "/live")
        history(content, entryId = 1L, chapterId = 1L, duration = 60_000L)
        history(content, entryId = 1L, chapterId = 2L, duration = 60_000L)
        log.record(content, 1L, Instant.fromEpochMilliseconds(1_000L), 60_000L)
        log.record(content, 2L, Instant.fromEpochMilliseconds(2_000L), 60_000L)
        when (type) {
            StoredType.MANGA ->
                exec("UPDATE chapter SET user_read = 1, user_bookmark = 1, user_last_page_read = 6, page_count = 20")
            StoredType.NOVELS -> {
                exec("UPDATE novel_chapters SET read = 1, bookmark = 1, last_text_progress = 800")
                exec(
                    "INSERT INTO novel_chapter_words(chapter_id, words, listened_ms) VALUES (1, 50, 5000), (2, 50, 5000)",
                )
            }
        }
        ChapterTombstoneRepositoryImpl(database).capturing(type, 1L, listOf(1L), emptyList()) {
            when (type) {
                StoredType.MANGA -> exec("DELETE FROM chapter WHERE id = 1")
                StoredType.NOVELS -> exec("DELETE FROM novel_chapters WHERE _id = 1")
            }
        }
    }

    private suspend fun savedChapter(type: StoredType) =
        ChapterTombstoneRepositoryImpl(database).getByOwners(type, listOf(1L)).getValue(1L).single()

    private suspend fun returnChapter(type: StoredType) {
        val restored = Revival("/missing", "/missing")
        ChapterTombstoneRepositoryImpl(database).capturing(type, 1L, emptyList(), listOf(restored)) {
            chapter(type.contentType, id = 3L, entryId = 1L, url = "/missing")
        }
    }

    private suspend fun checkProgress(type: StoredType) {
        when (type) {
            StoredType.MANGA -> count(
                "chapter WHERE user_read = 1 AND user_bookmark = 1 AND user_last_page_read = 6 AND page_count = 20",
            ) shouldBe 2L
            StoredType.NOVELS -> {
                count("novel_chapters WHERE read = 1 AND bookmark = 1 AND last_text_progress = 800") shouldBe 2L
                count("novel_chapter_words WHERE words = 50 AND listened_ms = 0") shouldBe 2L
            }
        }
    }

    private suspend fun historyCount(type: StoredType) = count(historyTable(type))

    private fun historyTable(type: StoredType) = when (type) {
        StoredType.MANGA -> "history"
        StoredType.NOVELS -> "novel_history"
    }

    /** Clear database runs this for both types; a reset row is one History no longer shows. */
    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `removing reset history removes only those chapters' rows and sessions`(type: ContentType) = runTest {
        entry(type, id = 1L, title = "Own")
        chapter(type, id = 1L, entryId = 1L, url = "/1")
        chapter(type, id = 2L, entryId = 1L, url = "/2")
        history(type, entryId = 1L, chapterId = 1L, duration = 60_000L, readAt = null)
        history(type, entryId = 1L, chapterId = 2L, duration = 60_000L)
        log.record(type, 1L, Instant.fromEpochMilliseconds(1_000L), 60_000L)
        log.record(type, 2L, Instant.fromEpochMilliseconds(2_000L), 60_000L)

        when (type) {
            ContentType.MANGA -> HistoryRepositoryImpl(database).deleteResetHistory()
            else -> NovelHistoryRepositoryImpl(database).deleteResetNovelHistory()
        }

        (count(if (type == ContentType.MANGA) "history" else "novel_history") to sessionCount(type)) shouldBe
            (1L to 1L)
    }

    @Test
    fun `removing reset novel history clears only those chapters' read aloud share`() = runTest {
        entry(ContentType.NOVELS, id = 1L, title = "Own")
        chapter(ContentType.NOVELS, id = 1L, entryId = 1L, url = "/1")
        chapter(ContentType.NOVELS, id = 2L, entryId = 1L, url = "/2")
        history(ContentType.NOVELS, entryId = 1L, chapterId = 1L, duration = 60_000L, readAt = null)
        history(ContentType.NOVELS, entryId = 1L, chapterId = 2L, duration = 60_000L)
        exec("INSERT INTO novel_chapter_words(chapter_id, words, listened_ms) VALUES (1, 10, 5000), (2, 10, 5000)")

        NovelHistoryRepositoryImpl(database).deleteResetNovelHistory()

        count("novel_chapter_words WHERE listened_ms > 0") shouldBe 1L
    }

    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `sessions read out by url restore onto the chapter with that url`(type: ContentType) = runTest {
        chapter(type, id = 1L, entryId = 1L, url = "/c1")
        chapter(type, id = 2L, entryId = 2L, url = "/c1")
        log.record(type, 1L, Instant.fromEpochMilliseconds(1_000L), 60_000L)

        log.restore(type, entryId = 2L, sessions = sessionsOf(type, entryId = 1L))

        sessionsOf(type, entryId = 2L) shouldBe
            listOf(UrlReadingSession("/c1", Instant.fromEpochMilliseconds(1_000L), 60_000L))
    }

    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `sessions read for several entries land on their own entry`(type: ContentType) = runTest {
        chapter(type, id = 1L, entryId = 1L, url = "/c1")
        chapter(type, id = 2L, entryId = 2L, url = "/c2")
        log.record(type, 1L, Instant.fromEpochMilliseconds(1_000L), 60_000L)
        log.record(type, 2L, Instant.fromEpochMilliseconds(2_000L), 30_000L)

        log.sessionsByUrl(type, listOf(1L, 2L, 3L)) shouldBe mapOf(
            1L to listOf(UrlReadingSession("/c1", Instant.fromEpochMilliseconds(1_000L), 60_000L)),
            2L to listOf(UrlReadingSession("/c2", Instant.fromEpochMilliseconds(2_000L), 30_000L)),
        )
    }

    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `a restored session whose chapter is gone is dropped`(type: ContentType) = runTest {
        chapter(type, id = 1L, entryId = 1L, url = "/c1")

        log.restore(type, 1L, listOf(UrlReadingSession("/gone", Instant.fromEpochMilliseconds(1_000L), 60_000L)))

        sessionCount(type) shouldBe 0L
    }

    /** A backup is a file: a corrupt length would have Statistics walk its days one at a time. */
    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `a restored session longer than a week is dropped`(type: ContentType) = runTest {
        chapter(type, id = 1L, entryId = 1L, url = "/c1")

        log.restore(type, 1L, listOf(UrlReadingSession("/c1", Instant.fromEpochMilliseconds(1_000L), Long.MAX_VALUE)))

        sessionCount(type) shouldBe 0L
    }

    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `a restored session with no time spent is dropped`(type: ContentType) = runTest {
        chapter(type, id = 1L, entryId = 1L, url = "/c1")

        log.restore(type, 1L, listOf(UrlReadingSession("/c1", Instant.fromEpochMilliseconds(1_000L), -5L)))

        sessionCount(type) shouldBe 0L
    }

    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `a move takes the source chapter's sessions to its target`(type: ContentType) = runTest {
        chapter(type, id = 1L, entryId = 1L, url = "/c1")
        chapter(type, id = 10L, entryId = 2L, url = "/c1")
        log.record(type, 1L, Instant.fromEpochMilliseconds(1_000L), 60_000L)

        log.move(type, targetBySourceChapter = mapOf(1L to 10L))

        (sessionsOf(type, entryId = 1L).size to sessionsOf(type, entryId = 2L).size) shouldBe (0 to 1)
    }

    /** A retried migration runs it again, which must add no time. */
    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `a move run twice leaves one session`(type: ContentType) = runTest {
        log.record(type, 1L, Instant.fromEpochMilliseconds(1_000L), 60_000L)

        repeat(2) { log.move(type, targetBySourceChapter = mapOf(1L to 10L)) }

        sessionCount(type) shouldBe 1L
    }

    /** The target already holding the same session, as a merge of the same reading from two devices can leave it. */
    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `a move onto a chapter already holding that session keeps one`(type: ContentType) = runTest {
        log.record(type, 1L, Instant.fromEpochMilliseconds(1_000L), 60_000L)
        log.record(type, 10L, Instant.fromEpochMilliseconds(1_000L), 60_000L)

        log.move(type, targetBySourceChapter = mapOf(1L to 10L))

        sessionCount(type) shouldBe 1L
    }

    /** Most read ranks by this, and names a series that left the library by the title it carries. */
    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `lifetime reading time sums an entry's history under its own title`(type: ContentType) = runTest {
        entry(type, id = 5L, title = "Own")
        chapter(type, id = 1L, entryId = 5L, url = "/1")
        chapter(type, id = 2L, entryId = 5L, url = "/2")
        history(type, entryId = 5L, chapterId = 1L, duration = 60_000L)
        history(type, entryId = 5L, chapterId = 2L, duration = 30_000L)

        log.readDurationByEntry(type) shouldBe listOf(EntryReadDuration(5L, "Own", 90_000L))
    }

    private suspend fun entry(type: ContentType, id: Long, title: String) = exec(
        if (type == ContentType.MANGA) {
            "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, " +
                "state_initialized, user_reader_flags, user_chapter_flags, " +
                "state_cover_last_modified, user_favorite_at, remote_update_strategy, " +
                "state_chapter_fetch_interval, user_notes, remote_memo) VALUES ($id, 1, " +
                "'m', '$title', 0, 0, 0, 0, 0, 0, 0, 0, '', '{}')"
        } else {
            "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, " +
                "favorite_at) VALUES ($id, 'src', 'n', '$title', 0, 0, 0, 0)"
        },
    )

    private suspend fun history(
        type: ContentType,
        entryId: Long,
        chapterId: Long,
        duration: Long,
        readAt: Long? = 1000L,
    ) = exec(
        if (type == ContentType.MANGA) {
            "INSERT INTO history(manga_id, chapter_id, read_at, read_duration) " +
                "VALUES ($entryId, $chapterId, $readAt, $duration)"
        } else {
            "INSERT INTO novel_history(chapter_id, last_read, time_read) VALUES ($chapterId, $readAt, $duration)"
        },
    )

    private suspend fun chapter(type: ContentType, id: Long, entryId: Long, url: String) = exec(
        if (type == ContentType.MANGA) {
            "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_chapter_number, remote_order, " +
                "remote_memo, user_read, user_bookmark, user_last_page_read, state_date_fetch) " +
                "VALUES ($id, $entryId, '$url', 'c', 1, 0, X'7B7D', 0, 0, 0, 0)"
        } else {
            "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, chapter_number, source_order, " +
                "date_fetch) VALUES ($id, $entryId, '$url', 'c', 0, 0, 1, 0, 0)"
        },
    )

    private suspend fun sessionsOf(type: ContentType, entryId: Long) =
        log.sessionsByUrl(type, listOf(entryId))[entryId].orEmpty()

    private suspend fun exec(sql: String) {
        driver.execute(null, sql, 0).await()
    }

    private suspend fun sessionCount(type: ContentType): Long =
        count(if (type == ContentType.MANGA) "reading_session" else "novel_reading_session")

    private suspend fun count(from: String): Long {
        return driver.executeQuery(
            null,
            "SELECT count(*) FROM $from",
            { cursor ->
                app.cash.sqldelight.db.QueryResult.Value(if (cursor.next().value) cursor.getLong(0)!! else 0L)
            },
            0,
        ).await()
    }
}
