package reikai.data.recovery

import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
data class RecoveryPoint(
    val id: String,
    val schema: Long,
    val appVersion: Int,
    val created: Long,
    val bytes: Long,
)

@Serializable
internal data class RecoveryState(
    val active: String = "",
    val point: RecoveryPoint? = null,
    val days: Int = 7,
    val pending: Boolean = false,
    val skipped: Boolean = false,
    val localChange: Boolean = false,
    val failedBuild: Long? = null,
    val review: Boolean = false,
    val previous: String? = null,
    val damaged: String? = null,
    val marker: Int? = null,
    val purging: Boolean = false,
)

// Only the durable record selects a generation. Neither file dates nor an abandoned candidate can
// promote a database after an interrupted restore. The empty id is the original installation.
internal class RecoveryFiles(private val original: File, val root: File) {
    private val mutex = Mutex()
    private val record = root.resolve("selection.json")
    private val owned = Regex("(copy|live)-[0-9a-f-]{36}\\.db(-wal|-shm|-journal)?")

    fun selected(id: String) = if (id.isEmpty()) original else named("live", id)
    fun snapshot(point: RecoveryPoint) = named("copy", point.id)

    private fun named(prefix: String, id: String): File {
        require(id.length == 36 && id.all { it in "0123456789abcdef-" })
        return root.resolve("$prefix-$id.db")
    }

    // The only synchronous shortcut needs no record read and cannot select a restored database.
    fun canUseOriginal(version: Long): Boolean = !record.exists() && !root.resolve("selected").exists() &&
        (!original.exists() || root.resolve("verified-$version").isFile)

    fun needsCheck(version: Long, state: RecoveryState): Boolean {
        if (state.pending || state.skipped || state.purging || state.review || state.failedBuild != null ||
            state.previous != null || state.marker != null || !root.resolve("verified-$version").isFile
        ) {
            return true
        }
        val live = selected(state.active)
        return !live.isFile || live.length() == 0L
    }

    /** Only the schema the library has now is verified, or an older build would open a newer library unchecked. */
    fun verified(version: Long) {
        val name = "verified-$version"
        root.listFiles { file -> file.name.startsWith("verified-") && file.name != name }?.forEach { it.delete() }
        val _ = root.resolve(name).createNewFile()
    }

    suspend fun <T> locked(action: suspend () -> T): T = mutex.withLock {
        check(root.isDirectory || root.mkdirs())
        RandomAccessFile(root.resolve("lock"), "rw").use { lock ->
            lock.channel.lock().use { action() }
        }
    }

    fun read(): RecoveryState {
        if (!record.exists()) {
            // Never interpret the loss of a pointer as permission to create an empty library.
            check(!root.resolve("selected").exists())
            check(checkNotNull(root.list()).none { it.startsWith("live-") && owned.matches(it) })
            return RecoveryState()
        }
        return Json.decodeFromString<RecoveryState>(record.readText()).also {
            require(it.days in setOf(1, 7, 30))
            require(it.previous != it.active && it.damaged != it.active)
            check(it.active.isNotEmpty() || !root.resolve("selected").exists())
            val _ = selected(it.active)
            it.point?.let { point -> snapshot(point) }
        }
    }

    fun publish(state: RecoveryState) {
        if (state.active.isNotEmpty()) {
            val _ = root.resolve("selected").createNewFile()
            sync(root)
        }
        val staged = root.resolve("selection.tmp")
        staged.outputStream().use {
            it.write(Json.encodeToString(state).toByteArray())
            it.fd.sync()
        }
        Files.move(
            staged.toPath(),
            record.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
        sync(root)
    }

    // The record is committed first, including a durable purge flag on explicit deletion. Even if
    // cleanup is interrupted, a later worker can only finish it, never select the discarded copy.
    fun discardUnselected(state: RecoveryState) {
        val keep = setOfNotNull(
            selected(state.active).name,
            state.previous?.let { selected(it).name },
            state.damaged?.let { selected(it).name },
            state.point?.let { snapshot(it).name },
        )
        checkNotNull(root.listFiles()).filter { owned.matches(it.name) }.forEach {
            if (it.name.substringBefore(".db") + ".db" !in keep) Files.deleteIfExists(it.toPath())
        }
        sync(root)
    }

    fun retire(previous: String, active: String) {
        check(previous != active)
        val old = selected(previous)
        for (suffix in listOf("-wal", "-shm", "-journal", "")) {
            Files.deleteIfExists(File(old.path + suffix).toPath())
        }
        sync(requireNotNull(old.parentFile))
    }

    private fun sync(directory: File) {
        check(directory.isDirectory)
        val fd = Os.open(directory.path, OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    }
}
