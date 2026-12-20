package reikai.novel.export

import android.content.Context
import java.io.File
import java.util.UUID

/**
 * The novels each EPUB export runs over, in a file named by its work: WorkManager's input holds 10 KB, about
 * 1,250 ids, and Select all in the library can pass more.
 */
class EpubExportIds(context: Context, folder: String = DIRECTORY) {

    // Each export its own folder, so one's pruning never takes another's ids
    private val directory = File(context.noBackupFilesDir, folder)

    fun write(work: UUID, novelIds: List<Long>) {
        directory.mkdirs()
        fileOf(work).writeText(novelIds.joinToString(","))
    }

    fun read(work: UUID): List<Long> =
        fileOf(work).takeIf { it.exists() }?.readText()?.split(',')?.mapNotNull { it.toLongOrNull() }.orEmpty()

    fun delete(work: UUID) {
        fileOf(work).delete()
    }

    /** Deletes every file but those of [unfinished] work, since work cancelled before it ran never deletes its own. */
    fun prune(unfinished: Set<UUID>) {
        val kept = unfinished.mapTo(HashSet()) { fileOf(it).name }
        directory.listFiles()?.filterNot { it.name in kept }?.forEach(File::delete)
    }

    private fun fileOf(work: UUID) = File(directory, "$work.ids")

    companion object {
        private const val DIRECTORY = "epub-export"
        const val PAGES = "pages-export"
    }
}
