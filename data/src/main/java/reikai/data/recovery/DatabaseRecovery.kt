package reikai.data.recovery

import android.content.Context
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import reikai.domain.recovery.RecoveryPurge
import tachiyomi.data.Database
import java.io.File
import java.util.UUID
import kotlin.time.Duration.Companion.days

sealed interface RecoveryIssue {
    data object Failure : RecoveryIssue
    data object UpgradeFailed : RecoveryIssue
    data object Replace : RecoveryIssue
    data object Review : RecoveryIssue
    data object FileConflict : RecoveryIssue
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

    fun needsCheck(): Boolean {
        val check = files.needsCheck(Database.Schema.version)
        if (!check) admitted = true
        return check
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
                return@locked RecoveryIssue.Review
            } else if (file.exists() && file.length() > 0) {
                file.connection().use { db ->
                    val version = db.version
                    check(version <= target)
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
    } catch (_: Exception) {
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
        } catch (_: UnsafeConversion) {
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
            val same = try {
                db.sameFiles(live, keepDamaged)
            } catch (_: android.database.SQLException) {
                return if (state.localChange || keepDamaged) RecoveryIssue.FileConflict else RecoveryIssue.Damaged
            }
            if (!same) return RecoveryIssue.FileConflict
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

    // Never replay a half-finished physical move. A changed local path requires resolving the move
    // in the current library before trying recovery again. No fuzzy file matching is safe here.
    private fun SQLiteConnection.sameFiles(live: File, keepDamaged: Boolean): Boolean {
        val pending = "SELECT EXISTS(SELECT 1 FROM local_file_journal) OR EXISTS(SELECT 1 FROM local_move_pending)"
        if (number(pending) != 0L || number("SELECT EXISTS(SELECT 1 FROM chapter_transfer)") != 0L) return false
        val unclaimed = number(
            "SELECT NOT EXISTS(SELECT 1 FROM chapter_file_claim) AND NOT EXISTS(SELECT 1 FROM chapter_relink)",
        ) != 0L
        if (live.length() == 0L) return !state.localChange && unclaimed
        try {
            prepare("ATTACH DATABASE ? AS current").use {
                it.bindText(1, live.absolutePath)
                check(!it.step())
            }
        } catch (e: android.database.SQLException) {
            // Keeping an unreadable original never grants permission to revive old file claims.
            if (keepDamaged) return unclaimed
            throw e
        }
        val liveVersion = number("PRAGMA current.user_version")
        // An interrupted upgrade can leave the original older than either local journal.
        if (liveVersion >= 76 && number("SELECT EXISTS(SELECT 1 FROM current.local_file_journal)") != 0L) return false
        if (liveVersion >= 106 && number("SELECT EXISTS(SELECT 1 FROM current.local_move_pending)") != 0L) return false
        if (liveVersion < 51 && keepDamaged) return unclaimed
        val queries = mutableListOf(
            "SELECT id, remote_url FROM #manga WHERE source_id = 0",
            "SELECT _id, url FROM #novels WHERE source = 'local'",
            "SELECT id, manga_id, remote_url FROM #chapter " +
                "WHERE manga_id IN (SELECT id FROM #manga WHERE source_id = 0)",
            "SELECT _id, novel_id, url FROM #novel_chapters " +
                "WHERE novel_id IN (SELECT _id FROM #novels WHERE source = 'local')",
        )
        // Migration 117 introduced these tables. A recovery id alone can name different releases.
        if (liveVersion < 118L) {
            if (!unclaimed) return false
        } else {
            if (number("SELECT EXISTS(SELECT 1 FROM current.chapter_transfer)") != 0L) return false
            for (table in listOf("chapter_file_claim", "chapter_relink")) {
                queries += "SELECT F.*, I.* FROM #$table F " +
                    "LEFT JOIN #chapter_recovery_identity I ON I.recovery_id = F.recovery_id"
            }
        }
        return queries.all {
            val before = it.replace("#", "main.")
            val current = it.replace("#", "current.")
            number("SELECT EXISTS($before EXCEPT $current) OR EXISTS($current EXCEPT $before)") == 0L
        }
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
    } catch (_: Exception) {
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
    } catch (_: Exception) {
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
