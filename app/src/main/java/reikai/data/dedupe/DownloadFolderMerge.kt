package reikai.data.dedupe

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.util.storage.DiskUtil
import logcat.LogPriority
import reikai.domain.download.DownloadIndexRules
import reikai.domain.download.hasRoomToCopy
import reikai.storage.IN_FLIGHT_SUFFIX
import reikai.storage.copyVerified
import reikai.storage.deleteTree
import reikai.storage.listOrNull
import reikai.storage.parkIfSpent
import reikai.storage.rename
import reikai.storage.retireMoved
import tachiyomi.core.common.util.system.logcat

/** What carrying one merged-away copy's folder did: whether a later run has anything left to try, and a change. */
internal data class FolderCarry(val finished: Boolean, val changed: Boolean)

/**
 * Merges a merged-away copy's download folder into the survivor's, one chapter at a time, by copy and delete, since
 * storage cannot move a file between folders. A chapter the survivor lacks is copied under [COPY_SUFFIX] from a
 * trusted listing and checked against one, renamed into place, and only then cleared from the source: a chapter
 * file is deleted, a chapter folder set aside under a hidden name neither index reads, never deleted, since a
 * download can be the only copy left, and so is the source folder once the run has emptied it. A chapter the
 * survivor has is left in both, and nothing is ever overwritten. Rules: docs/dev/subsystems/data-and-backup.md.
 */
internal object DownloadFolderMerge {

    /** Ends in the downloaders' suffix, so neither index lists a copy in progress; no download name ends this way. */
    const val COPY_SUFFIX = "_merge$IN_FLIGHT_SUFFIX"

    /** With [keepFrom], each chapter is only copied, and [from] keeps it: a title more than one source must read. */
    fun merge(context: Context, from: UniFile, into: UniFile, keepFrom: Boolean = false): FolderCarry {
        // A failed listing reads as empty, so the survivor's chapters would all look missing
        val intoListed = into.listOrNull(context) ?: return FolderCarry(finished = false, changed = false)
        // A copy an interrupted run left behind, whose source it never deleted
        intoListed.filter { it.name.orEmpty().endsWith(COPY_SUFFIX) }.forEach { it.deleteTree() }
        val kept = intoListed.mapNotNullTo(HashSet()) { it.name?.lowercase() }
        // A failed listing reads as empty, which would count every chapter in it as moved
        val listed = from.listOrNull(context) ?: return FolderCarry(finished = false, changed = false)
        // A half-written download is no chapter yet, and a name the survivor has is its own download of the chapter
        val chapters = listed.filter { entry ->
            val name = entry.name ?: return@filter false
            DownloadIndexRules.isIndexed(name) && name.lowercase() !in kept
        }
        val bytes = chapters.sumOf(::sizeOf)
        if (!hasRoomToCopy(DiskUtil.getAvailableStorageSpace(into), bytes)) {
            logcat(LogPriority.WARN) { "No room to merge ${from.name} into ${into.name}: $bytes bytes" }
            return FolderCarry(finished = false, changed = false)
        }

        val results = chapters.map { move(context, it, into, keepFrom) }
        val placed = results.count { it == Moved.PLACED }
        // Only a folder this run took chapters from is set aside, and only once a trusted listing shows it spent: what
        // an earlier run set aside in it counts as spent, anything else still listed keeps it
        val parked = !keepFrom && placed > 0 && from.parkIfSpent(context)
        if (!parked && Moved.LEFT in results) {
            logcat { "Merged ${from.name} into ${into.name}; the chapters the survivor already had stay in it" }
        }
        val empty = results.count { it == Moved.EMPTY }
        if (empty > 0) logcat { "Left $empty empty chapter folders in ${from.name}" }
        return FolderCarry(finished = Moved.FAILED !in results, changed = placed > 0)
    }

    private enum class Moved { PLACED, LEFT, EMPTY, FAILED }

    private fun move(context: Context, chapter: UniFile, into: UniFile, keepFrom: Boolean): Moved {
        val name = chapter.name ?: return Moved.FAILED
        if (chapter.isDirectory) {
            // A listing that failed is tried again later; a folder truly empty has nothing to lose, so it is done
            val pages = chapter.listOrNull(context) ?: return Moved.FAILED
            if (pages.isEmpty()) return Moved.EMPTY
        }
        val tempName = name + COPY_SUFFIX
        val copy = runCatching { into.copyVerified(context, chapter, tempName) }
            .onFailure { logcat(LogPriority.WARN, it) { "Copying $name into ${into.name} failed" } }
            .getOrNull() ?: return Moved.FAILED
        // A download for the survivor may have written the name since the listing
        if (into.findFile(name) != null) {
            copy.deleteTree()
            return Moved.LEFT
        }
        if (!copy.rename(name)) {
            copy.deleteTree()
            return Moved.FAILED
        }
        if (!keepFrom &&
            !chapter.retireMoved(copy)
        ) {
            logcat(LogPriority.WARN) { "Merged $name, but its old copy still stands" }
        }
        return Moved.PLACED
    }

    private fun sizeOf(file: UniFile): Long =
        if (file.isDirectory) file.listFiles().orEmpty().sumOf(::sizeOf) else file.length()
}
