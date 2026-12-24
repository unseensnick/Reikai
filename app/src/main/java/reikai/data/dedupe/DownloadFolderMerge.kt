package reikai.data.dedupe

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.Downloader
import eu.kanade.tachiyomi.util.storage.DiskUtil
import logcat.LogPriority
import reikai.domain.download.DownloadIndexRules
import reikai.domain.download.hasRoomToCopy
import reikai.storage.listFilesOrNull
import tachiyomi.core.common.util.system.logcat

/** What carrying one merged-away copy's folder did: whether a later run has anything left to try, and a change. */
internal data class FolderCarry(val finished: Boolean, val changed: Boolean)

/**
 * Merges a merged-away copy's download folder into the survivor's, one chapter at a time, by copy and delete, since
 * storage cannot move a file between folders. A chapter the survivor lacks is copied under [COPY_SUFFIX], checked
 * against its source, renamed into place, and only then deleted from the source. A chapter the survivor has is left
 * in both, and nothing is ever overwritten. Every listing a delete rests on must be whole.
 * Rules: docs/dev/subsystems/data-and-backup.md.
 */
internal object DownloadFolderMerge {

    /** Ends in the downloaders' suffix, so neither index lists a copy in progress; no download name ends this way. */
    const val COPY_SUFFIX = "_merge" + Downloader.TMP_DIR_SUFFIX

    fun merge(context: Context, from: UniFile, into: UniFile): FolderCarry {
        // A listing cut short hides a chapter the survivor has, or one still to move, so a later run tries again
        val survivors = into.listFilesOrNull(context) ?: return FolderCarry(finished = false, changed = false)
        val entries = from.listFilesOrNull(context) ?: return FolderCarry(finished = false, changed = false)
        // A copy an interrupted run left behind, whose source it never deleted
        val (leftovers, own) = survivors.partition { it.name.orEmpty().endsWith(COPY_SUFFIX) }
        leftovers.forEach { it.delete() }
        val kept = own.mapNotNullTo(HashSet()) { it.name?.lowercase() }
        // A half-written download is no chapter yet, and a name the survivor has is its own download of the chapter
        val chapters = entries.filter { entry ->
            val name = entry.name ?: return@filter false
            DownloadIndexRules.isIndexed(name) && name.lowercase() !in kept
        }
        val bytes = chapters.sumOf(::sizeOf)
        if (!hasRoomToCopy(DiskUtil.getAvailableStorageSpace(into), bytes)) {
            logcat(LogPriority.WARN) { "No room to merge ${from.name} into ${into.name}: $bytes bytes" }
            return FolderCarry(finished = false, changed = false)
        }

        val results = chapters.map { move(context, it, into) }
        val placed = results.count { it == Moved.PLACED }
        // Only a folder this run emptied goes
        if (placed == entries.size && placed > 0 && from.listFilesOrNull(context)?.isEmpty() == true) {
            from.delete()
        } else if (placed > 0 || results.any { it == Moved.LEFT }) {
            logcat { "Merged ${from.name} into ${into.name}; the chapters the survivor already had stay in it" }
        }
        return FolderCarry(finished = Moved.FAILED !in results, changed = placed > 0)
    }

    private enum class Moved { PLACED, LEFT, FAILED }

    private fun move(context: Context, chapter: UniFile, into: UniFile): Moved {
        val name = chapter.name ?: return Moved.FAILED
        if (chapter.isDirectory) {
            // A downloaded chapter folder always holds pages, so an empty one is no chapter
            val pages = chapter.listFilesOrNull(context) ?: return Moved.FAILED
            if (pages.isEmpty()) return Moved.LEFT
        }
        val tempName = name + COPY_SUFFIX
        val copy = runCatching { copyOf(context, chapter, into, tempName) }
            .onFailure { logcat(LogPriority.WARN, it) { "Copying $name into ${into.name} failed" } }
            .getOrNull()
        if (copy == null || !isSameTree(context, chapter, copy)) {
            into.findFile(tempName)?.delete()
            return Moved.FAILED
        }
        // A download for the survivor may have written the name since the listing; the storage then renames to a
        // free "name (1)" instead, so the rename is judged by the name it produced
        if (into.findFile(name) != null) {
            copy.delete()
            return Moved.LEFT
        }
        if (!copy.renameTo(name) || copy.name != name) {
            copy.delete()
            return Moved.FAILED
        }
        if (!chapter.delete()) logcat(LogPriority.WARN) { "Merged $name, but its old copy could not be deleted" }
        return Moved.PLACED
    }

    private fun copyOf(context: Context, source: UniFile, parent: UniFile, name: String): UniFile {
        if (source.isDirectory) {
            val dir = checkNotNull(parent.createDirectory(name)) { "No folder $name" }
            val entries = checkNotNull(source.listFilesOrNull(context)) { "$name could not be listed whole" }
            entries.forEach { copyOf(context, it, dir, checkNotNull(it.name)) }
            return dir
        }
        val file = checkNotNull(parent.createFile(name)) { "No file $name" }
        source.openInputStream().use { input -> file.openOutputStream().use { input.copyTo(it) } }
        return file
    }

    /** The same names at every level and every file the same length; a content hash would read it all again. */
    private fun isSameTree(context: Context, source: UniFile, copy: UniFile): Boolean {
        if (source.isDirectory != copy.isDirectory) return false
        if (!source.isDirectory) return source.length() == copy.length()
        val sources = source.listFilesOrNull(context) ?: return false
        val copies = copy.listFilesOrNull(context)?.associateBy { it.name } ?: return false
        return sources.isNotEmpty() && sources.size == copies.size &&
            sources.all { entry -> copies[entry.name]?.let { isSameTree(context, entry, it) } == true }
    }

    private fun sizeOf(file: UniFile): Long =
        if (file.isDirectory) file.listFiles().orEmpty().sumOf(::sizeOf) else file.length()
}
