package reikai.data.export

import android.content.Context
import kotlinx.coroutines.CancellationException
import tachiyomi.core.common.util.lang.withIOContext
import java.io.File
import java.util.UUID

/**
 * The entries or chapters each export runs over, in a file named by its work: WorkManager's input holds 10 KB, about
 * 1,250 ids, and Select all in the library can pass more. Each kind of export keeps its own [folder].
 */
class ExportIds(context: Context, folder: String) {

    // Each kind its own folder, so one's pruning never takes another's ids
    private val directory = File(context.noBackupFilesDir, folder)

    fun write(work: UUID, ids: List<Long>) {
        directory.mkdirs()
        fileOf(work).writeText(ids.joinToString(","))
    }

    /** [work]'s ids, null when its file is gone, which no export it was written for can run without. */
    fun read(work: UUID): List<Long>? =
        fileOf(work).takeIf { it.exists() }?.readText()?.split(',')?.mapNotNull { it.toLongOrNull() }

    fun delete(work: UUID) {
        fileOf(work).delete()
    }

    /**
     * [export] over [work]'s ids, deleted once it ends only where [isOver]: WorkManager runs an export the system
     * stopped again from the same input, which must still find them. An export that throws keeps them too; nothing
     * runs it again, and the next export's [prune] takes them.
     */
    suspend fun <T> exporting(work: UUID, isOver: () -> Boolean, export: suspend (List<Long>?) -> T): T {
        val result = try {
            export(withIOContext { read(work) })
        } catch (e: CancellationException) {
            // Not suspended, so a cancel still deletes
            if (isOver()) delete(work)
            throw e
        }
        if (isOver()) delete(work)
        return result
    }

    /** Deletes every file but those of [unfinished] work, since work cancelled before it ran never deletes its own. */
    fun prune(unfinished: Set<UUID>) {
        val kept = unfinished.mapTo(HashSet()) { fileOf(it).name }
        directory.listFiles()?.filterNot { it.name in kept }?.forEach(File::delete)
    }

    private fun fileOf(work: UUID) = File(directory, "$work.ids")
}
