package reikai.data.recovery

import android.content.Context
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import logcat.LogPriority
import reikai.domain.recovery.RecoveryPurge
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.Database
import java.io.File
import java.util.UUID
import kotlin.time.Duration.Companion.days

sealed interface RecoveryIssue {
    data object Failure : RecoveryIssue
    data object NewerDatabase : RecoveryIssue
    data object UpgradeFailed : RecoveryIssue
    data object Replace : RecoveryIssue
    data object Review : RecoveryIssue
    data object FileConflict : RecoveryIssue
    data object PendingMove : RecoveryIssue
    data object Damaged : RecoveryIssue
    data class Storage(val required: Long, val canSkip: Boolean) : RecoveryIssue
}

enum class RecoveryChoice { REPLACE, SKIP, RESTORE, RESTORE_DAMAGED, CANCEL }

internal data class UpgradeSpace(val upgrade: Long, val snapshot: Long) {
    fun check(free: Long, copying: Boolean): RecoveryIssue.Storage? = when {
        free < upgrade -> RecoveryIssue.Storage(upgrade, false)
        copying && free < upgrade + snapshot -> RecoveryIssue.Storage(upgrade + snapshot, true)
        else -> null
    }
}

class DatabaseRecovery internal constructor(
    private val files: RecoveryFiles,
    private val build: () -> Long,
    private val now: () -> Long = System::currentTimeMillis,
    private val free: () -> Long = { files.root.usableSpace },
) : RecoveryPurge {
    companion object {
        @Volatile
        private var instance: DatabaseRecovery? = null

        internal suspend fun beforeFileChange() {
            instance?.markFilesChanged()
        }

        fun queueStore(name: String): String = instance?.queueName(name) ?: name

        fun get(context: Context): DatabaseRecovery = instance ?: synchronized(this) {
            val app = context.applicationContext
            instance ?: DatabaseRecovery(
                files = RecoveryFiles(app.getDatabasePath("tachiyomi.db"), app.noBackupFilesDir.resolve("recovery")),
                build = { app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime },
            ).also { instance = it }
        }
    }

    @Volatile private var state = RecoveryState()

    @Volatile private var admitted = false

    @Volatile private var choice: RecoveryChoice? = null
    val point get() = state.point
    val days get() = state.days
    val restored get() = state.active.isNotEmpty()
    val expires get() = point?.created?.plus(days.days.inWholeMilliseconds)
    override fun hasCopy() = point != null || state.purging || state.previous != null || state.damaged != null

    fun admitOriginal(): Boolean {
        admitted = files.canUseOriginal(Database.Schema.version)
        return admitted
    }

    // A verified library still needs its selected file, queue namespace and copy retention loaded
    // together under the lock. Read these on IO before any repository is constructed.
    suspend fun needsCheck(): Boolean = try {
        locked {
            val check = choice != null || files.needsCheck(Database.Schema.version, state) ||
                expires?.let { it <= now() } == true
            admitted = !check
            check
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logcat(LogPriority.ERROR, e) { "Could not check the library database" }
        true
    }

    internal fun databaseFile(): File {
        check(admitted)
        return files.selected(state.active)
    }

    // Never bind an old id-only download or pending delete to a restored row, even across restarts.
    fun queueName(original: String): String {
        check(admitted)
        return if (state.active.isEmpty()) original else "$original-${state.active}"
    }

    fun migrationFromVersion(current: Int) = state.marker ?: current

    suspend fun markerApplied() {
        if (state.marker != null) locked { publish(state.copy(marker = null)) }
    }

    private fun publish(next: RecoveryState) {
        files.publish(next)
        state = next
    }

    private suspend fun <T> locked(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        files.locked {
            state = files.read()
            block()
        }
    }

    fun choose(action: RecoveryChoice) {
        choice = action
    }

    suspend fun prepare(oldAppVersion: Int): RecoveryIssue? = try {
        locked {
            val action = choice
            choice = null
            if (state.purging) finishPurge()
            val file = files.selected(state.active)
            val target = Database.Schema.version
            files.discardUnselected(state)
            if (state.review && action == RecoveryChoice.CANCEL) publish(state.copy(review = false))
            if (state.failedBuild == build()) return@locked RecoveryIssue.UpgradeFailed
            if (action == RecoveryChoice.RESTORE || action == RecoveryChoice.RESTORE_DAMAGED) {
                restore(file, action == RecoveryChoice.RESTORE_DAMAGED)?.let { return@locked it }
            } else if (state.review || (file.length() == 0L && point != null)) {
                if (file.length() > 0L) {
                    try {
                        if (file.connection().use { it.version } > target) return@locked RecoveryIssue.NewerDatabase
                    } catch (_: android.database.SQLException) {
                        // An unreadable original still needs the separate damaged-file recovery path.
                    }
                }
                return@locked RecoveryIssue.Review
            } else if (file.exists() && file.length() > 0) {
                file.connection().use { db ->
                    val version = db.version
                    if (version > target) return@locked RecoveryIssue.NewerDatabase
                    if (needsSnapshot(version, target)) {
                        upgrade(file, db, version, oldAppVersion, action)?.let { return@locked it }
                    } else if (state.pending || state.previous != null) {
                        // The last process can die after committing an older build's upgrade but before
                        // clearing pending. Finish any remaining safe migrations before retiring its copy.
                        db.checkDatabase(version)
                        if (version < target) {
                            convert(file, db, version, db.number("PRAGMA data_version"))?.let { return@locked it }
                        }
                    }
                }
            } else {
                check(state.active.isEmpty() && !state.pending)
            }
            // Open with a new connection before retiring the prior generation or enabling expiry.
            if (state.pending || state.previous != null) {
                files.selected(state.active).connection().use { it.checkDatabase(target) }
                state.previous?.let { files.retire(it, state.active) }
                publish(state.copy(previous = null, pending = false, skipped = false, failedBuild = null))
            }
            expire()
            files.verified(target)
            admitted = true
            null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logcat(LogPriority.ERROR, e) { "Could not prepare the library database" }
        RecoveryIssue.Failure
    }

    private suspend fun upgrade(
        file: File,
        db: SQLiteConnection,
        version: Long,
        appVersion: Int,
        action: RecoveryChoice?,
    ): RecoveryIssue? {
        db.execSQL("PRAGMA journal_mode=WAL")
        val size = db.number("PRAGMA page_count") * db.number("PRAGMA page_size")
        val space = UpgradeSpace(upgrade = size * 3, snapshot = size + 1024 * 1024)
        val revision = db.number("PRAGMA data_version")
        val old = point
        val skip = action == RecoveryChoice.SKIP || (state.pending && state.skipped && action == null)
        val reuse = !skip && state.pending && !state.skipped && old != null && old.schema == version &&
            sameSource(file, old)
        val copying = !skip && !reuse
        space.check(free(), copying)?.let { return it }
        if (copying && old != null && action != RecoveryChoice.REPLACE &&
            (state.pending || now() < checkNotNull(expires))
        ) {
            return RecoveryIssue.Replace
        }
        val verified = if (copying) {
            val candidate = RecoveryPoint(UUID.randomUUID().toString(), version, appVersion, now(), 0)
            val output = files.snapshot(candidate)
            val schema = db.snapshotForUpgrade(file, output, version)
            check(db.number("PRAGMA data_version") == revision)
            candidate.copy(schema = schema, bytes = output.length())
        } else {
            old
        }
        publish(
            state.copy(
                point = verified,
                pending = true,
                skipped = skip,
                localChange = !copying && state.localChange,
                failedBuild = null,
            ),
        )
        files.discardUnselected(state)
        return convert(file, db, version, revision)
    }

    // Only on an interrupted upgrade. A data_version value cannot be compared across process death.
    private fun sameSource(file: File, point: RecoveryPoint): Boolean {
        val copy = files.snapshot(point)
        if (copy.length() != point.bytes) return false
        if (!copy.connection().use { it.isValid(point.schema) }) return false
        return file.connection().use { db ->
            db.prepare("ATTACH DATABASE ? AS saved").use {
                it.bindText(1, copy.absolutePath)
                check(!it.step())
            }
            db.prepare("SELECT name FROM main.sqlite_schema WHERE type='table' AND name NOT LIKE 'sqlite_%'").use {
                while (it.step()) {
                    val table = it.getText(0)
                    if (!table.matches(Regex("[a-zA-Z0-9_]+"))) return false
                    val a = "SELECT * FROM main.$table"
                    val b = "SELECT * FROM saved.$table"
                    if (db.number("SELECT EXISTS($a EXCEPT $b) OR EXISTS($b EXCEPT $a)") != 0L) return false
                }
                true
            }
        }
    }

    private suspend fun convert(file: File, db: SQLiteConnection, version: Long, revision: Long): RecoveryIssue? {
        try {
            upgradeDatabase(file, db, version, revision)
        } catch (e: UnsafeConversion) {
            logcat(LogPriority.ERROR, e) { "The library upgrade failed its checks" }
            publish(state.copy(failedBuild = build()))
            return RecoveryIssue.UpgradeFailed
        }
        return null
    }

    private suspend fun restore(live: File, keepDamaged: Boolean): RecoveryIssue? {
        if (keepDamaged && (state.localChange || state.damaged != null)) return RecoveryIssue.FileConflict
        val saved = checkNotNull(point)
        val source = files.snapshot(saved)
        check(source.length() == saved.bytes)
        val id = UUID.randomUUID().toString()
        val candidate = files.selected(id)
        UpgradeSpace(saved.bytes * 4, 0).check(free(), false)?.let { return it }
        source.connection().use {
            it.checkDatabase(saved.schema)
            it.snapshot(candidate, saved.schema)
        }
        candidate.connection().use { db ->
            db.execSQL("PRAGMA journal_mode=WAL")
            if (saved.schema < Database.Schema.version) {
                // A failed candidate must never blacklist the current, healthy live generation.
                upgradeDatabase(candidate, db, saved.schema, db.number("PRAGMA data_version"))
            }
        }
        candidate.connection().use { db ->
            db.checkDatabase(Database.Schema.version)
            try {
                db.fileIssue(live, keepDamaged)?.let { return it }
            } catch (_: android.database.SQLException) {
                return if (state.localChange || keepDamaged) RecoveryIssue.FileConflict else RecoveryIssue.Damaged
            }
        }
        // Selection and the app migration marker must change together. Never overwrite an open file
        // or reuse an old database name with an unrelated WAL.
        publish(
            state.copy(
                active = id,
                previous = state.active.takeUnless { keepDamaged },
                damaged = if (keepDamaged) state.active else state.damaged,
                marker = saved.appVersion,
                review = false,
                pending = true,
                failedBuild = null,
            ),
        )
        return null
    }

    private fun SQLiteConnection.fileIssue(live: File, keepDamaged: Boolean): RecoveryIssue? {
        val pending = "SELECT EXISTS(SELECT 1 FROM local_file_journal) OR EXISTS(SELECT 1 FROM local_move_pending)"
        if (number(pending) != 0L || number("SELECT EXISTS(SELECT 1 FROM chapter_transfer)") != 0L) {
            return RecoveryIssue.PendingMove
        }
        val unclaimed = number(
            "SELECT NOT EXISTS(SELECT 1 FROM chapter_file_claim) " +
                "AND NOT EXISTS(SELECT 1 FROM chapter_relink WHERE storage_root IS NOT NULL)",
        ) != 0L
        if (live.length() == 0L) return RecoveryIssue.FileConflict.takeUnless { !state.localChange && unclaimed }
        try {
            prepare("ATTACH DATABASE ? AS current").use {
                it.bindText(1, live.absolutePath)
                check(!it.step())
            }
        } catch (e: android.database.SQLException) {
            // Keeping an unreadable original never grants permission to revive old file claims.
            if (keepDamaged) return RecoveryIssue.FileConflict.takeUnless { unclaimed }
            throw e
        }
        val liveVersion = number("PRAGMA current.user_version")
        // A saved restore choice must not replace a library this build cannot inspect.
        if (liveVersion > Database.Schema.version) return RecoveryIssue.NewerDatabase
        // An interrupted upgrade can leave the original older than either local journal.
        if ((liveVersion >= 76 && number("SELECT EXISTS(SELECT 1 FROM current.local_file_journal)") != 0L) ||
            (liveVersion >= 92 && number("SELECT EXISTS(SELECT 1 FROM current.local_move_pending)") != 0L) ||
            (liveVersion >= 94 && number("SELECT EXISTS(SELECT 1 FROM current.chapter_transfer)") != 0L)
        ) {
            return RecoveryIssue.PendingMove
        }
        if (liveVersion < 51 && keepDamaged) return RecoveryIssue.FileConflict.takeUnless { unclaimed }
        // Migration 93 introduced these tables. A recovery id alone can name different releases.
        if (liveVersion < 94L) {
            if (!unclaimed) return RecoveryIssue.FileConflict
        } else {
            for (table in listOf("chapter_file_claim", "chapter_relink")) {
                // Link repairs with no file can roll back with the database. File ownership cannot.
                val files = if (table == "chapter_relink") " WHERE F.storage_root IS NOT NULL" else ""
                val query = "SELECT F.*, I.* FROM #$table F " +
                    "LEFT JOIN #chapter_recovery_identity I ON I.recovery_id = F.recovery_id$files"
                val before = query.replace("#", "main.")
                val current = query.replace("#", "current.")
                if (number("SELECT EXISTS($before EXCEPT $current) OR EXISTS($current EXCEPT $before)") != 0L) {
                    return RecoveryIssue.FileConflict
                }
            }
        }
        val mangaSeries = sameLocalPaths(
            "SELECT id, source_id, remote_url FROM #manga WHERE id IN local_ids",
            "SELECT id FROM #manga WHERE source_id = 0",
        )
        val novelSeries = sameLocalPaths(
            "SELECT _id, source, url FROM #novels WHERE _id IN local_ids",
            "SELECT _id FROM #novels WHERE source = 'local'",
        )
        if (!mangaSeries || !novelSeries) return RecoveryIssue.FileConflict
        val manga = sameLocalPaths(
            "SELECT id, manga_id, remote_url FROM #chapter WHERE id IN local_ids",
            "SELECT id FROM #chapter WHERE manga_id IN (SELECT id FROM #manga WHERE source_id = 0)",
        )
        val novels = sameLocalPaths(
            "SELECT _id, novel_id, url FROM #novel_chapters WHERE _id IN local_ids",
            "SELECT _id FROM #novel_chapters WHERE novel_id IN (SELECT _id FROM #novels WHERE source = 'local')",
        )
        return if (manga && novels) null else RecoveryIssue.FileConflict
    }

    // A pure addition or removal cannot reassign a surviving file. Include IDs that were local on
    // either side, so ownership changes to a remote title also appear as a replacement.
    private fun SQLiteConnection.sameLocalPaths(rows: String, ids: String): Boolean {
        val before = rows.replace("#", "main.")
        val current = rows.replace("#", "current.")
        val removed = "EXISTS($before EXCEPT $current)"
        val added = "EXISTS($current EXCEPT $before)"
        val conflict = if (state.localChange) "$removed OR $added" else "$removed AND $added"
        return number(
            "WITH local_ids AS (${ids.replace("#", "main.")} UNION ${ids.replace("#", "current.")}) " +
                "SELECT $conflict",
        ) == 0L
    }

    private suspend fun markFilesChanged() {
        if (point != null && !state.localChange) {
            locked {
                if (point != null && !state.localChange) publish(state.copy(localChange = true))
            }
        }
    }

    // The crash process can request review even when a library query prevents Settings opening.
    // Never open a database there. Recheck the same copy on tap in case expiry or a purge won.
    suspend fun crashReviewId(): String? = locked { reviewableId() }

    private fun reviewableId(): String? {
        val saved = point ?: return null
        if (state.purging || state.pending || state.failedBuild == build()) return null
        if (!state.review && now() >= checkNotNull(expires)) return null
        val copy = files.snapshot(saved)
        return saved.id.takeIf { copy.isFile && copy.length() == saved.bytes }
    }

    suspend fun reviewOnRestart(expectedId: String? = point?.id) = locked {
        check(expectedId != null && reviewableId() == expectedId)
        publish(state.copy(review = true))
    }

    suspend fun retain(days: Int) = locked {
        require(days == 1 || days == 7 || days == 30)
        publish(state.copy(days = days))
        expire()
    }

    suspend fun expireIfDue(): Boolean = try {
        locked {
            if (state.purging) finishPurge()
            expire()
            true
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logcat(LogPriority.ERROR, e) { "Could not remove the library's recovery copy" }
        false
    }

    private fun expire() {
        if (state.pending || state.review || state.failedBuild != null || state.previous != null) return
        if ((expires ?: return) <= now()) finishPurge()
    }

    override suspend fun purge(): Boolean = try {
        locked {
            if (hasCopy()) finishPurge()
            true
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logcat(LogPriority.ERROR, e) { "Could not remove the library's recovery copy" }
        false
    }

    private fun finishPurge() {
        publish(state.copy(point = null, purging = true, review = false))
        state.previous?.let { files.retire(it, state.active) }
        state.damaged?.let { files.retire(it, state.active) }
        files.discardUnselected(state.copy(previous = null, damaged = null))
        publish(state.copy(previous = null, damaged = null, purging = false))
    }
}
