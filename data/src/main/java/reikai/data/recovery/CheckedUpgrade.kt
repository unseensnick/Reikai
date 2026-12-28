package reikai.data.recovery

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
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

internal fun SQLiteConnection.isValid(expected: Long): Boolean = try {
    checkDatabase(expected)
    true
} catch (_: IllegalStateException) {
    false
} catch (_: android.database.SQLException) {
    false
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

// 112 and 113 normalize legacy group labels. 114 rebuilds the manga chapter table.
// Appending an unrelated column or index must not trigger a second snapshot.
internal fun needsSnapshot(from: Long, to: Long): Boolean = from > 0 && (112L..114L).any { it in from..<to }

// A damaged unique index can admit duplicate rows that VACUUM cannot copy. Only 50 and 51 know
// how to merge those rows. Run those repairs on a private clone before accepting it as a snapshot.
internal suspend fun SQLiteConnection.snapshotForUpgrade(file: File, destination: File, source: Long): Long {
    if (source !in 43L..51L || isValid(source)) {
        snapshot(destination, source)
        return source
    }
    check(!destination.exists())
    check(number("PRAGMA wal_checkpoint(TRUNCATE)") == 0L)
    file.inputStream().use { input ->
        execSQL("BEGIN IMMEDIATE")
        try {
            // A writer may have committed between the checkpoint and this lock.
            check(File(file.path + "-wal").length() == 0L)
            destination.outputStream().use { output -> check(input.copyTo(output) == file.length()) }
        } finally {
            execSQL("ROLLBACK")
        }
    }
    val repaired = object : SqlSchema<QueryResult.AsyncValue<Unit>> by Database.Schema {
        override val version = 52L
    }
    openForUpgrade(destination, repaired)
    destination.connection().use {
        it.execSQL("VACUUM")
        check(it.number("PRAGMA wal_checkpoint(TRUNCATE)") == 0L)
        it.checkDatabase(repaired.version)
    }
    RandomAccessFile(destination, "rw").use { it.fd.sync() }
    return repaired.version
}

internal suspend fun upgradeDatabase(file: File, observer: SQLiteConnection, source: Long, revision: Long) {
    openForUpgrade(file, CheckedUpgrade(observer, source, revision))
}

private suspend fun openForUpgrade(file: File, schema: SqlSchema<QueryResult.AsyncValue<Unit>>) {
    val driver = DatabaseBindings.upgradeDriver(file, schema)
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
        // Migration 118 invalidates only the disposable mappings. Still compare every release and user edit.
        val expected = if (baseline <= 118L && newVersion > 118L) {
            preserved - "merged_chapter_unit" - "merged_novel_chapter_unit"
        } else {
            preserved
        }
        checkReleaseState(driver, expected, "before") {
            // The group migrations can rewrite labels. Once converted, the rebuild must keep
            // both the original download spelling and the individual credits byte for byte.
            if (baseline < 114L) Database.Schema.migrate(driver, baseline, 114L).await()
            checkReleaseState(driver, credits, "credited") {
                Database.Schema.migrate(driver, maxOf(baseline, 114L), newVersion, *callbacks).await()
            }
        }
        if (oldVersion <= 114L) {
            driver.requireEmpty("SELECT 1 FROM chapter WHERE unavailable_at IS NOT NULL LIMIT 1")
            driver.requireEmpty("SELECT 1 FROM novel_chapters WHERE unavailable_at IS NOT NULL LIMIT 1")
        }
        driver.requireEmpty(
            "SELECT 1 FROM history h JOIN chapter c ON h.chapter_id = c.id WHERE c.manga_id != h.manga_id LIMIT 1",
        )
        driver.requireEmpty("PRAGMA foreign_key_check")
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
    "merged_chapter_unit" to "*",
    "merged_novel_chapter_unit" to "*",
    "manga_chapter_copy_mark" to "*",
    "novel_chapter_copy_mark" to "*",
    "manga_chapter_number_override" to "*",
    "novel_chapter_number_override" to "*",
    "manga_chapter_tombstone" to "*",
    "novel_chapter_tombstone" to "*",
    "manga_chapter_tombstone_session" to "*",
    "novel_chapter_tombstone_session" to "*",
)

private val credits = mapOf(
    "chapter" to "id, remote_scanlator, remote_scanlators",
    "novel_chapters" to "_id, scanlator, scanlators",
)

internal class UnsafeConversion : IllegalStateException()

private suspend fun SqlDriver.requireEmpty(sql: String) {
    val valid = executeQuery(null, sql, { cursor ->
        QueryResult.AsyncValue { !cursor.next().await() }
    }, 0).await()
    if (!valid) throw UnsafeConversion()
}

private suspend fun checkReleaseState(
    driver: SqlDriver,
    fieldsByTable: Map<String, String>,
    prefix: String,
    migrate: suspend () -> Unit,
) {
    // These temporary tables belong only to the short-lived upgrade connection.
    fieldsByTable.forEach { (table, fields) ->
        val sql = "CREATE TEMP TABLE ${prefix}_$table AS SELECT $fields FROM $table"
        val _ = driver.execute(null, sql, 0).await()
    }
    migrate()
    fieldsByTable.forEach { (table, fields) ->
        val current = "SELECT $fields FROM $table"
        val previous = "SELECT * FROM ${prefix}_$table"
        driver.requireEmpty("$current EXCEPT $previous LIMIT 1")
        driver.requireEmpty("$previous EXCEPT $current LIMIT 1")
    }
}
