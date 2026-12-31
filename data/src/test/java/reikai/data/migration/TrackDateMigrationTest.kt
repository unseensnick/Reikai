package reikai.data.migration

import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.track.trackDateOf
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import java.io.File
import kotlin.time.Instant

/** 96.sqm's reading of a stored date, held to the rule a backup of the same library is restored by. */
class TrackDateMigrationTest {

    private lateinit var file: File
    private lateinit var driver: JdbcSqliteDriver

    @BeforeEach
    fun setUp() = runTest {
        file = File.createTempFile("track-dates", ".db")
        File("src/main/sqldelight/43.db").copyTo(file, overwrite = true)
        driver = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
        DatabaseBindings.providesDatabase(driver).transaction {
            Database.Schema.migrate(driver, 43, BEFORE).await()
        }
    }

    @AfterEach
    fun tearDown() {
        driver.close()
        file.delete()
    }

    @ParameterizedTest(name = "{0}, tracker by {1}")
    @CsvSource(
        "manga_track, tracker_id, manga_id, id",
        "novel_tracks, sync_id, novel_id, _id",
    )
    fun `a stored date reads as a backup's does`(table: String, tracker: String, entry: String, id: String) = runTest {
        val dates = ZONES.map { LocalDate(2026, 7, 14).atStartOfDayIn(TimeZone.of(it)) } +
            Instant.parse("2026-01-05T22:31:07.250Z")
        val rows = dates.flatMap { date -> listOf(1L, 3L, 10L).map { date to it } }
        rows.forEachIndexed { index, (date, trackerId) ->
            exec(
                "INSERT INTO $table($id, $entry, $tracker, remote_id, title, last_chapter_read, total_chapters, " +
                    "status, score, remote_url, start_date, finish_date) VALUES (${index + 1}, ${index + 1}, " +
                    "$trackerId, 1, 't', 0, 0, 1, 0, 'u', ${date.toEpochMilliseconds()}, 0)",
            )
        }

        DatabaseBindings.providesDatabase(driver).transaction {
            Database.Schema.migrate(driver, BEFORE, BEFORE + 1).await()
        }

        val zone = TimeZone.currentSystemDefault()
        texts("SELECT started_on FROM $table ORDER BY $id")
            .map { tachiyomi.domain.track.model.TrackDate.parse(it!!) } shouldBe
            rows.map { (date, trackerId) -> trackDateOf(date, trackerId, zone) }
        // 0 is a date nobody knows, not a day in 1970
        texts("SELECT DISTINCT finished_on FROM $table") shouldBe listOf(null)
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource("manga, state_chapter_next_update", "novels, next_update")
    fun `the next update becomes the day it was the midnight of`(table: String, column: String) = runTest {
        val day = LocalDate(2026, 7, 14)
        val midnight = day.atStartOfDayIn(TimeZone.currentSystemDefault()).toEpochMilliseconds()
        exec(if (table == "manga") MANGA_ROW else NOVEL_ROW)
        exec("UPDATE $table SET $column = $midnight")

        DatabaseBindings.providesDatabase(driver).transaction {
            Database.Schema.migrate(driver, BEFORE, BEFORE + 1).await()
        }

        texts("SELECT $column FROM $table") shouldBe listOf(day.toEpochDays().toString())
    }

    private suspend fun exec(sql: String) {
        val _ = driver.execute(null, sql, 0).await()
    }

    private suspend fun texts(sql: String): List<String?> = driver.executeQuery(
        null,
        sql,
        { cursor ->
            val rows = mutableListOf<String?>()
            while (cursor.next().value) rows += cursor.getString(0)
            QueryResult.Value(rows)
        },
        0,
    ).await()

    private companion object {
        const val BEFORE = 96L
        const val MANGA_ROW =
            "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, state_initialized, " +
                "user_reader_flags, user_chapter_flags, state_cover_last_modified, user_favorite_at, " +
                "remote_update_strategy, state_chapter_fetch_interval, user_notes, remote_memo) " +
                "VALUES (1, 1, 'a', 'Alpha', 0, 0, 0, 0, 0, 0, 0, 0, '', '{}')"
        const val NOVEL_ROW =
            "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                "VALUES (1, 'src', 'a', 'Alpha', 0, 0, 0, 0)"
        val ZONES = listOf("UTC", "Europe/Berlin", "Asia/Tokyo", "America/New_York", "Asia/Kathmandu")
    }
}
