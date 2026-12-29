package reikai.data.chapter

import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import reikai.data.exec
import reikai.data.rows
import reikai.domain.backup.ReleaseDecision
import reikai.domain.chapter.ChapterTombstone
import reikai.domain.chapter.Revival
import reikai.domain.chapter.TombstoneSession
import reikai.domain.library.StoredType
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import kotlin.time.Instant

/**
 * One rule for every write of a kept reading state onto something that already holds state, for both
 * types: read and bookmark stick, progress, length, listened time and history time take the larger, the
 * fetch date the earlier, history the later read, sessions the union. The paths that meet an existing
 * state: a capture, a restore or a move onto a tombstone (each with either side the newer, since the SQL
 * writes the rule out per statement), a tombstone applied onto a row, a restored tombstone onto a row,
 * and a restored chapter onto the tombstone waiting for it.
 */
class ChapterTombstoneFoldConformanceTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database
    private val repository get() = ChapterTombstoneRepositoryImpl(database)

    @BeforeEach
    fun setUp() = runTest {
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
        Database.Schema.create(driver).await()
        database = DatabaseBindings.providesDatabase(driver)
    }

    @AfterEach
    fun tearDown() = driver.close()

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a confirmed part follows a missing file through a folder rename and return`(type: Type) = runTest {
        type.seedOwner(driver)
        type.seedRow(driver, CHAPTER, URL, OLDER)
        val edit = ReleaseDecision("coverage", false, "5:5:2:3", "device", 4)
        type.saveDecision(CHAPTER, edit)
        when (type) {
            Type.MANGA -> database.release_referenceQueries.putMangaKey(CHAPTER, "local")
            Type.NOVEL -> database.release_referenceQueries.putNovelKey(CHAPTER, "local")
        }

        repository.capturing(type.storedType, OWNER, listOf(CHAPTER), emptyList()) {
            type.deleteRow(database, CHAPTER)
        }
        repository.getByOwners(type.storedType, listOf(OWNER)).getValue(OWNER).single().coverage shouldBe edit
        repository.move(type.storedType, OWNER, URL, OWNER, MOVED_URL)
        val returned = CHAPTER + 1
        repository.capturing(type.storedType, OWNER, emptyList(), listOf(Revival(MOVED_URL, MOVED_URL))) {
            type.seedRow(driver, returned, MOVED_URL, NEWER)
        }

        type.decision(returned) shouldBe edit
        val key = when (type) {
            Type.MANGA -> database.release_referenceQueries.resolveMangaRelease("local", OWNER)
            Type.NOVEL -> database.release_referenceQueries.resolveNovelRelease("local", OWNER)
        }
        key.awaitAsOne() shouldBe returned
        type.count(driver, "${type.tombstoneTable}_key") shouldBe 0L
        type.count(driver, "${type.tombstoneTable}_coverage") shouldBe 0L
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an explicit reset survives stale or unrelated backups during absence and after return`(type: Type) = runTest {
        type.seedOwner(driver)
        val prior = ReleaseDecision("coverage", false, "5:6:1:1", "device", 3)
        val reset = prior.copy(cleared = true, value = null, revision = 4)
        val old = OLDER.tombstone(type).copy(coverage = prior, releaseKey = "same")
        val other = old.copy(coverage = prior.copy(origin = "another device", revision = 9))
        repository.restore(type.storedType, OWNER, listOf(old), emptyList())
        repository.restore(type.storedType, OWNER, listOf(old.copy(coverage = reset)), emptyList())
        repository.restore(type.storedType, OWNER, listOf(old, other), emptyList())
        type.seedRow(driver, CHAPTER, URL, NEWER)
        repository.settle(type.storedType, OWNER, listOf(URL))
        type.decision(CHAPTER) shouldBe reset

        repository.restore(type.storedType, OWNER, listOf(other, old), listOf(URL))
        type.decision(CHAPTER) shouldBe reset
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a deliberately forgotten folder cannot attach its coverage to a future file`(type: Type) = runTest {
        type.seedOwner(driver)
        val edit = ReleaseDecision("coverage", false, "5:6:1:1", "writer", 1)
        val removed = OLDER.tombstone(type).copy(url = "Series/v1/c1", coverage = edit)
        repository.restore(type.storedType, OWNER, listOf(removed), emptyList())
        repository.forget(type.storedType, OWNER, listOf("Series/v1/"), emptyList())
        type.count(driver, "${type.tombstoneTable}_coverage") shouldBe 0L
    }

    private suspend fun Type.saveDecision(id: Long, edit: ReleaseDecision) {
        val queries = database.release_referenceQueries
        when (this) {
            Type.MANGA -> queries.putMangaDecision(id, edit.field, 0, edit.value, edit.origin, edit.revision)
            Type.NOVEL -> queries.putNovelDecision(id, edit.field, 0, edit.value, edit.origin, edit.revision)
        }
    }

    private suspend fun Type.decision(id: Long): ReleaseDecision {
        val decisions = if (this == Type.MANGA) "manga_release_decision" else "novel_release_decision"
        return driver.rows(
            "SELECT cleared, value, origin, revision FROM $decisions WHERE chapter_id = $id AND field = 'coverage'",
        ) {
            ReleaseDecision("coverage", it.getLong(0) == 1L, it.getString(1), it.getString(2)!!, it.getLong(3)!!)
        }.single()
    }

    @ParameterizedTest
    @MethodSource("orders")
    fun `a row captured onto a kept state keeps the newer of each`(type: Type, order: Order) = runTest {
        type.seedOwner(driver)
        type.seedTombstone(driver, URL, order.held)
        type.seedRow(driver, CHAPTER, URL, order.incoming)

        repository.capturing(type.storedType, OWNER, listOf(CHAPTER), emptyList()) {
            type.deleteRow(database, CHAPTER)
        }

        type.tombstoneState(driver, URL) shouldBe type.of(FOLDED)
    }

    // A never-read side has no history, length or listened time at all, and SQLite's MAX is NULL beside a NULL.
    @ParameterizedTest
    @MethodSource("neverReadOrders")
    fun `a never-read row captured onto a kept state loses none of its history`(
        type: Type,
        held: State,
        incoming: State,
    ) = runTest {
        type.seedOwner(driver)
        type.seedTombstone(driver, URL, held)
        type.seedRow(driver, CHAPTER, URL, incoming)

        repository.capturing(type.storedType, OWNER, listOf(CHAPTER), emptyList()) {
            type.deleteRow(database, CHAPTER)
        }

        type.tombstoneState(driver, URL) shouldBe type.of(OLDER)
    }

    @ParameterizedTest
    @MethodSource("neverReadOrders")
    fun `a never-read kept state restored onto one already there loses none of its history`(
        type: Type,
        held: State,
        incoming: State,
    ) = runTest {
        type.seedOwner(driver)
        type.seedTombstone(driver, URL, held)

        repository.restore(type.storedType, OWNER, listOf(incoming.tombstone(type)), emptyList())

        type.tombstoneState(driver, URL) shouldBe type.of(OLDER)
    }

    @ParameterizedTest
    @MethodSource("neverReadOrders")
    fun `a never-read kept state moved onto one already there loses none of its history`(
        type: Type,
        held: State,
        incoming: State,
    ) = runTest {
        type.seedOwner(driver)
        type.seedTombstone(driver, URL, held)
        type.seedTombstone(driver, MOVED_URL, incoming)

        repository.move(type.storedType, OWNER, MOVED_URL, OWNER, URL)

        type.tombstoneState(driver, URL) shouldBe type.of(OLDER)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a kept state applied onto a row keeps the newer of each and is spent`(type: Type) = runTest {
        type.seedOwner(driver)
        type.seedTombstone(driver, URL, OLDER)
        type.seedRow(driver, CHAPTER, URL, NEWER)

        repository.capturing(type.storedType, OWNER, emptyList(), listOf(Revival(URL, URL))) {}

        type.spentOnto(driver, URL) shouldBe Triple(type.of(FOLDED), 0L, 0L)
    }

    @ParameterizedTest
    @MethodSource("orders")
    fun `a restored kept state folds onto the one already there`(type: Type, order: Order) = runTest {
        type.seedOwner(driver)
        type.seedTombstone(driver, URL, order.held)

        repository.restore(type.storedType, OWNER, listOf(order.incoming.tombstone()), emptyList())

        type.tombstoneState(driver, URL) shouldBe type.of(FOLDED)
    }

    @ParameterizedTest
    @MethodSource("orders")
    fun `a kept state moved onto one already there keeps the newer of each and leaves nothing behind`(
        type: Type,
        order: Order,
    ) = runTest {
        type.seedOwner(driver)
        type.seedTombstone(driver, URL, order.held)
        type.seedTombstone(driver, MOVED_URL, order.incoming)

        repository.move(type.storedType, OWNER, MOVED_URL, OWNER, URL)

        Triple(type.tombstoneState(driver, URL), type.urls(driver), type.count(driver, type.sessionTable)) shouldBe
            Triple(type.of(FOLDED), listOf(URL), 2L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a restored kept state meets the row at its url and is spent on it`(type: Type) = runTest {
        type.seedOwner(driver)
        type.seedRow(driver, CHAPTER, URL, OLDER)

        repository.restore(type.storedType, OWNER, listOf(NEWER.tombstone()), emptyList())

        type.spentOnto(driver, URL) shouldBe Triple(type.of(FOLDED), 0L, 0L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a restored chapter spends the kept state waiting at its url`(type: Type) = runTest {
        type.seedOwner(driver)
        type.seedTombstone(driver, URL, NEWER)
        type.seedRow(driver, CHAPTER, URL, OLDER)

        repository.restore(type.storedType, OWNER, emptyList(), listOf(URL))

        type.spentOnto(driver, URL) shouldBe Triple(type.of(FOLDED), 0L, 0L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a backup reads a kept state back whole`(type: Type) = runTest {
        type.seedOwner(driver)
        type.seedTombstone(driver, URL, NEWER)

        repository.getByOwners(type.storedType, listOf(OWNER)).getValue(OWNER) shouldBe listOf(NEWER.tombstone(type))
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `forgetting a prefix drops the kept states under it with their sessions and no other`(type: Type) = runTest {
        type.seedOwner(driver)
        type.seedTombstone(driver, "Series/v1/c1", NEWER)
        type.seedTombstone(driver, "Series/v10/c1", NEWER)

        repository.forget(type.storedType, OWNER, listOf("Series/v1/"), emptyList())

        listOf(type.urls(driver), type.count(driver, type.sessionTable)) shouldBe listOf(listOf("Series/v10/c1"), 1L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a series removed from the database drops its kept states and their sessions`(type: Type) = runTest {
        type.seedOwner(driver)
        type.seedTombstone(driver, URL, NEWER)

        type.deleteOwner(driver)

        (type.count(driver, type.tombstoneTable) to type.count(driver, type.sessionTable)) shouldBe (0L to 0L)
    }

    /** The user state hanging off one chapter, row or tombstone, in the shape both types share. */
    data class State(
        val read: Boolean,
        val bookmark: Boolean,
        val progress: Long,
        val length: Long,
        val listened: Long,
        val dateFetch: Long,
        val historyReadAt: Long?,
        val historyDuration: Long,
        val sessions: List<Pair<Long, Long>>,
    ) {
        /** Never opened: no history row, no word count and no listened time, so each reads back NULL. */
        val neverRead get() = historyReadAt == null

        fun tombstone(type: Type? = null) = ChapterTombstone(
            url = URL,
            read = read,
            bookmark = bookmark,
            progress = progress,
            length = length.takeUnless { neverRead && type == Type.NOVEL },
            listenedMs = if (type == Type.MANGA || neverRead) null else listened,
            dateFetch = Instant.fromEpochMilliseconds(dateFetch),
            historyReadAt = historyReadAt?.let(Instant::fromEpochMilliseconds),
            historyDuration = historyDuration.takeUnless { neverRead },
            sessions = sessions.map { TombstoneSession(it.first, it.second) },
            removedAt = 0,
        )
    }

    enum class Type(val storedType: StoredType) {
        MANGA(StoredType.MANGA) {
            override val tombstoneTable = "manga_chapter_tombstone"
            override val sessionTable = "manga_chapter_tombstone_session"

            override suspend fun seedOwner(driver: JdbcSqliteDriver) = driver.exec(
                "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, state_initialized, " +
                    "user_reader_flags, user_chapter_flags, user_favorite_at, remote_update_strategy, " +
                    "state_chapter_fetch_interval, user_notes, remote_memo) VALUES " +
                    "($OWNER, 0, 'Series', 'T', 0, 0, 0, 0, 0, 0, 0, '', '{}')",
            )

            override suspend fun seedRow(driver: JdbcSqliteDriver, id: Long, url: String, state: State) = with(state) {
                driver.exec(
                    "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_chapter_number, remote_order, " +
                        "remote_memo, user_read, user_bookmark, user_last_page_read, page_count, state_date_fetch) " +
                        "VALUES ($id, $OWNER, '$url', 'c', 1.0, 0, '{}', ${read.bit()}, ${bookmark.bit()}, " +
                        "$progress, $length, $dateFetch)",
                )
                if (!neverRead) {
                    driver.exec(
                        "INSERT INTO history(manga_id, chapter_id, read_at, read_duration) " +
                            "VALUES ($OWNER, $id, $historyReadAt, $historyDuration)",
                    )
                }
                sessions.forEach { (at, duration) ->
                    driver.exec(
                        "INSERT INTO reading_session(chapter_id, ended_at, duration) VALUES ($id, $at, $duration)",
                    )
                }
            }

            override suspend fun seedTombstone(driver: JdbcSqliteDriver, url: String, state: State) = with(state) {
                driver.exec(
                    "INSERT INTO manga_chapter_tombstone(manga_id, url, read, bookmark, " +
                        "last_page_read, page_count, date_fetch, history_read_at, history_read_duration, removed_at) " +
                        "VALUES " +
                        "($OWNER, '$url', ${read.bit()}, ${bookmark.bit()}, $progress, $length, $dateFetch, " +
                        "$historyReadAt, ${historyDuration.takeUnless { neverRead }}, 0)",
                )
                sessions.forEach { (at, duration) ->
                    driver.exec(
                        "INSERT INTO manga_chapter_tombstone_session(manga_id, url, ended_at, duration) " +
                            "VALUES ($OWNER, '$url', $at, $duration)",
                    )
                }
            }

            override suspend fun rowState(driver: JdbcSqliteDriver, url: String): State {
                val row = driver.rows(
                    "SELECT C.user_read, C.user_bookmark, C.user_last_page_read, C.page_count, C.state_date_fetch, " +
                        "H.read_at, H.read_duration FROM chapter C LEFT JOIN history H ON H.chapter_id = C.id " +
                        "WHERE C.remote_url = '$url'",
                ) { c -> (0..6).map { c.getLong(it) } }.single()
                val sessions = driver.rows(
                    "SELECT S.ended_at, S.duration FROM reading_session S " +
                        "INNER JOIN chapter C ON C.id = S.chapter_id WHERE C.remote_url = '$url' ORDER BY S.ended_at",
                ) { it.getLong(0)!! to it.getLong(1)!! }
                return State(row[0] == 1L, row[1] == 1L, row[2]!!, row[3]!!, 0, row[4]!!, row[5], row[6] ?: 0, sessions)
            }

            override suspend fun tombstoneState(driver: JdbcSqliteDriver, url: String): State {
                val row = driver.rows(
                    "SELECT read, bookmark, last_page_read, page_count, date_fetch, history_read_at, " +
                        "history_read_duration FROM manga_chapter_tombstone WHERE url = '$url'",
                ) { c -> (0..6).map { c.getLong(it) } }.single()
                val sessions = driver.rows(
                    "SELECT ended_at, duration FROM manga_chapter_tombstone_session WHERE url = '$url' " +
                        "ORDER BY ended_at",
                ) { it.getLong(0)!! to it.getLong(1)!! }
                return State(row[0] == 1L, row[1] == 1L, row[2]!!, row[3]!!, 0, row[4]!!, row[5], row[6] ?: 0, sessions)
            }

            override suspend fun deleteRow(database: Database, id: Long) {
                database.chapterQueries.removeChaptersWithIds(listOf(id))
            }

            override suspend fun deleteOwner(driver: JdbcSqliteDriver) =
                driver.exec("DELETE FROM manga WHERE id = $OWNER")
        },
        NOVEL(StoredType.NOVELS) {
            override val tombstoneTable = "novel_chapter_tombstone"
            override val sessionTable = "novel_chapter_tombstone_session"

            override suspend fun seedOwner(driver: JdbcSqliteDriver) = driver.exec(
                "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                    "VALUES ($OWNER, 'src', 'Series', 'T', 0, 0, 0, 0)",
            )

            override suspend fun seedRow(driver: JdbcSqliteDriver, id: Long, url: String, state: State) = with(state) {
                driver.exec(
                    "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, last_text_progress, " +
                        "chapter_number, source_order, date_fetch) VALUES ($id, $OWNER, '$url', 'c', ${read.bit()}, " +
                        "${bookmark.bit()}, $progress, 1.0, 0, $dateFetch)",
                )
                if (!neverRead) {
                    driver.exec(
                        "INSERT INTO novel_history(chapter_id, last_read, time_read) " +
                            "VALUES ($id, $historyReadAt, $historyDuration)",
                    )
                    driver.exec(
                        "INSERT INTO novel_chapter_words(chapter_id, words, listened_ms) VALUES ($id, $length, $listened)",
                    )
                }
                sessions.forEach { (at, duration) ->
                    driver.exec(
                        "INSERT INTO novel_reading_session(chapter_id, ended_at, duration) " +
                            "VALUES ($id, $at, $duration)",
                    )
                }
            }

            override suspend fun seedTombstone(driver: JdbcSqliteDriver, url: String, state: State) = with(state) {
                driver.exec(
                    "INSERT INTO novel_chapter_tombstone(novel_id, url, read, bookmark, " +
                        "last_text_progress, words, listened_ms, date_fetch, history_last_read, history_time_read, " +
                        "removed_at) VALUES ($OWNER, '$url', ${read.bit()}, ${bookmark.bit()}, $progress, " +
                        "${length.takeUnless { neverRead }}, ${listened.takeUnless { neverRead }}, $dateFetch, " +
                        "$historyReadAt, ${historyDuration.takeUnless { neverRead }}, 0)",
                )
                sessions.forEach { (at, duration) ->
                    driver.exec(
                        "INSERT INTO novel_chapter_tombstone_session(novel_id, url, ended_at, duration) " +
                            "VALUES ($OWNER, '$url', $at, $duration)",
                    )
                }
            }

            override suspend fun rowState(driver: JdbcSqliteDriver, url: String): State {
                val row = driver.rows(
                    "SELECT C.read, C.bookmark, C.last_text_progress, W.words, W.listened_ms, C.date_fetch, " +
                        "H.last_read, H.time_read FROM novel_chapters C " +
                        "LEFT JOIN novel_history H ON H.chapter_id = C._id " +
                        "LEFT JOIN novel_chapter_words W ON W.chapter_id = C._id WHERE C.url = '$url'",
                ) { c -> (0..7).map { c.getLong(it) } }.single()
                val sessions = driver.rows(
                    "SELECT S.ended_at, S.duration FROM novel_reading_session S " +
                        "INNER JOIN novel_chapters C ON C._id = S.chapter_id WHERE C.url = '$url' ORDER BY S.ended_at",
                ) { it.getLong(0)!! to it.getLong(1)!! }
                return State(
                    row[0] == 1L, row[1] == 1L, row[2]!!, row[3] ?: 0, row[4] ?: 0, row[5]!!, row[6], row[7] ?: 0,
                    sessions,
                )
            }

            override suspend fun tombstoneState(driver: JdbcSqliteDriver, url: String): State {
                val row = driver.rows(
                    "SELECT read, bookmark, last_text_progress, words, listened_ms, date_fetch, history_last_read, " +
                        "history_time_read FROM novel_chapter_tombstone WHERE url = '$url'",
                ) { c -> (0..7).map { c.getLong(it) } }.single()
                val sessions = driver.rows(
                    "SELECT ended_at, duration FROM novel_chapter_tombstone_session WHERE url = '$url' " +
                        "ORDER BY ended_at",
                ) { it.getLong(0)!! to it.getLong(1)!! }
                return State(
                    row[0] == 1L, row[1] == 1L, row[2]!!, row[3] ?: 0, row[4] ?: 0, row[5]!!, row[6], row[7] ?: 0,
                    sessions,
                )
            }

            override suspend fun deleteRow(database: Database, id: Long) {
                database.novel_chaptersQueries.delete(id)
            }

            override suspend fun deleteOwner(driver: JdbcSqliteDriver) =
                driver.exec("DELETE FROM novels WHERE _id = $OWNER")
        },
        ;

        abstract val tombstoneTable: String
        abstract val sessionTable: String

        abstract suspend fun seedOwner(driver: JdbcSqliteDriver)

        abstract suspend fun seedRow(driver: JdbcSqliteDriver, id: Long, url: String, state: State)

        abstract suspend fun seedTombstone(driver: JdbcSqliteDriver, url: String, state: State)

        abstract suspend fun rowState(driver: JdbcSqliteDriver, url: String): State

        abstract suspend fun tombstoneState(driver: JdbcSqliteDriver, url: String): State

        abstract suspend fun deleteRow(database: Database, id: Long)

        abstract suspend fun deleteOwner(driver: JdbcSqliteDriver)

        /** [state] as this type keeps it: a manga chapter has no read-aloud time. */
        fun of(state: State) = if (this == MANGA) state.copy(listened = 0) else state

        suspend fun urls(driver: JdbcSqliteDriver) =
            driver.rows("SELECT url FROM $tombstoneTable ORDER BY url") { it.getString(0)!! }

        suspend fun count(driver: JdbcSqliteDriver, table: String) =
            driver.rows("SELECT count(*) FROM $table") { it.getLong(0)!! }.single()

        /** The row at [url], and what is left of the kept states and their sessions once one was spent on it. */
        suspend fun spentOnto(driver: JdbcSqliteDriver, url: String) =
            Triple(rowState(driver, url), count(driver, tombstoneTable), count(driver, sessionTable))
    }

    /** Which of the two states a key already holds and which arrives onto it, since the fold must not care. */
    enum class Order(val held: State, val incoming: State) {
        OLDER_HELD(OLDER, NEWER),
        NEWER_HELD(NEWER, OLDER),
    }

    companion object {
        private const val OWNER = 1L
        private const val CHAPTER = 7L
        private const val URL = "Series/c1"
        private const val MOVED_URL = "Other/c1"

        @JvmStatic
        fun orders() = Type.entries.flatMap { type -> Order.entries.map { Arguments.of(type, it) } }

        @JvmStatic
        fun neverReadOrders() = Type.entries.flatMap { type ->
            listOf(Arguments.of(type, OLDER, NEVER_READ), Arguments.of(type, NEVER_READ, OLDER))
        }

        /** State read first: read, further along in a shorter chapter, fetched earlier, read earlier, one session. */
        private val OLDER = State(true, false, 9, 20, 500, 300, 100, 60, listOf(1_000L to 30L))

        /** State read since: unread again, a page in, a longer chapter, fetched later, read later, another session. */
        private val NEWER = State(false, true, 3, 25, 400, 500, 200, 90, listOf(2_000L to 40L))

        /** A copy never opened, fetched after both: it adds nothing, so a fold with it keeps the other whole. */
        private val NEVER_READ = State(false, false, 0, 0, 0, 1_000, null, 0, emptyList())

        private val FOLDED = State(true, true, 9, 25, 500, 300, 200, 90, listOf(1_000L to 30L, 2_000L to 40L))

        private fun Boolean.bit() = if (this) 1 else 0
    }
}
