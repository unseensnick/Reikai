package reikai.data.recovery

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.cash.sqldelight.db.AfterVersion
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import java.io.File
import java.io.RandomAccessFile

internal fun File.connection(): SQLiteConnection {
    check(isFile && length() > 0)
    return BundledSQLiteDriver().open(absolutePath)
}

internal fun SQLiteConnection.number(sql: String): Long = prepare(sql).use {
    check(it.step())
    it.getLong(0)
}

internal val SQLiteConnection.version get() = number("PRAGMA user_version")

internal fun SQLiteConnection.checkDatabase(expected: Long) {
    check(version == expected)
    prepare("PRAGMA integrity_check").use { check(it.step() && it.getText(0) == "ok" && !it.step()) }
    prepare("PRAGMA foreign_key_check").use { check(!it.step()) }
}

internal fun SQLiteConnection.snapshot(destination: File, sourceVersion: Long) {
    check(!destination.exists())
    prepare("VACUUM INTO ?").use {
        it.bindText(1, destination.absolutePath)
        check(!it.step())
    }
    RandomAccessFile(destination, "rw").use { it.fd.sync() }
    destination.connection().use { it.checkDatabase(sourceVersion) }
}

// 112 and 113 normalize legacy group labels. Register later destructive conversions explicitly.
// Appending an unrelated column or index must not trigger a second snapshot.
internal fun needsSnapshot(from: Long, to: Long): Boolean = from > 0 && (112L in from..<to || 113L in from..<to)

internal suspend fun upgradeDatabase(file: File, observer: SQLiteConnection, source: Long, revision: Long) {
    val driver = DatabaseBindings.upgradeDriver(file, CheckedUpgrade(observer, source, revision))
    try {
        driver.executeQuery(null, "SELECT 1", { QueryResult.Value(Unit) }, 0).await()
    } finally {
        driver.close()
    }
}

// The AndroidX driver calls migrate inside BEGIN IMMEDIATE. Its writer already excludes a second
// commit, so the same observer that took the snapshot can close the copy-to-upgrade race here.
private class CheckedUpgrade(
    private val observer: SQLiteConnection,
    private val source: Long,
    private val revision: Long,
) : SqlSchema<QueryResult.AsyncValue<Unit>> by Database.Schema {
    override fun create(driver: SqlDriver) = QueryResult.AsyncValue<Unit> { error("Missing upgrade source") }

    override fun migrate(
        driver: SqlDriver,
        oldVersion: Long,
        newVersion: Long,
        vararg callbacks: AfterVersion,
    ) = QueryResult.AsyncValue {
        check(oldVersion == source && observer.number("PRAGMA data_version") == revision)
        // Earlier schemas have different layouts. Reach the last known layout in this same transaction.
        val baseline = maxOf(oldVersion, 112L)
        if (baseline > oldVersion) Database.Schema.migrate(driver, oldVersion, baseline).await()
        checkReleaseState(driver) {
            Database.Schema.migrate(driver, baseline, newVersion, *callbacks).await()
        }
    }
}

// Explicit projections omit only the fields the conversion is allowed to rewrite. Every projection
// includes the row key. Counts alone miss progress or flags swapped between otherwise valid owners.
private val preserved = mapOf(
    "chapter" to "id, manga_id, remote_url, remote_name, remote_chapter_number, remote_date_upload, remote_order, " +
        "remote_memo, user_read, user_bookmark, user_last_page_read, state_date_fetch, page_count, name_folded",
    "novel_chapters" to "_id, novel_id, url, name, read, bookmark, last_text_progress, chapter_number, " +
        "source_order, date_fetch, date_upload, page, raw_chapter_number, name_folded",
    "history" to "*",
    "novel_history" to "*",
    "reading_session" to "*",
    "novel_reading_session" to "*",
    "novel_chapter_words" to "*",
    "manga_chapter_copy_mark" to "*",
    "novel_chapter_copy_mark" to "*",
    "manga_chapter_number_override" to "*",
    "novel_chapter_number_override" to "*",
    "manga_chapter_tombstone" to "*",
    "novel_chapter_tombstone" to "*",
    "manga_chapter_tombstone_session" to "*",
    "novel_chapter_tombstone_session" to "*",
)

internal class UnsafeConversion : IllegalStateException()

internal suspend fun checkReleaseState(driver: SqlDriver, migrate: suspend () -> Unit) {
    suspend fun empty(sql: String) {
        val valid = driver.executeQuery(null, sql, { cursor ->
            QueryResult.AsyncValue { !cursor.next().await() }
        }, 0).await()
        if (!valid) throw UnsafeConversion()
    }
    // These temporary tables belong only to the short-lived upgrade connection.
    preserved.forEach { (table, fields) ->
        val _ = driver.execute(null, "CREATE TEMP TABLE before_$table AS SELECT $fields FROM $table", 0).await()
    }
    migrate()
    empty("SELECT 1 FROM history h JOIN chapter c ON h.chapter_id = c.id WHERE c.manga_id != h.manga_id LIMIT 1")
    preserved.forEach { (table, fields) ->
        val current = "SELECT $fields FROM $table"
        val previous = "SELECT * FROM before_$table"
        empty("$current EXCEPT $previous LIMIT 1")
        empty("$previous EXCEPT $current LIMIT 1")
    }
    empty("PRAGMA foreign_key_check")
}
