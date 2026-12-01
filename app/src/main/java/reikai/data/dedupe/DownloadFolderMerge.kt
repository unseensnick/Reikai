package reikai.data.dedupe

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.util.storage.DiskUtil
import logcat.LogPriority
import reikai.domain.download.DownloadIndexRules
import reikai.domain.download.hasRoomToCopy
import reikai.storage.IN_FLIGHT_SUFFIX
import reikai.storage.copyVerified
import reikai.storage.createNew
import reikai.storage.deleteTree
import reikai.storage.folderRecovering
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

    fun merge(context: Context, from: UniFile, into: UniFile): FolderCarry {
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

        val results = chapters.map { move(context, it, into) }
        val placed = results.count { it == Moved.PLACED }
        // Only a folder this run took chapters from is set aside, and only once a trusted listing shows it spent: what
        // an earlier run set aside in it counts as spent, anything else still listed keeps it
        val parked = placed > 0 && from.parkIfSpent(context)
        if (!parked && Moved.LEFT in results) {
            logcat { "Merged ${from.name} into ${into.name}; the chapters the survivor already had stay in it" }
        }
        if (Moved.EMPTY in
            results
        ) {
            logcat { "Left ${results.count { it == Moved.EMPTY }} empty chapter folders in ${from.name}" }
        }
        return FolderCarry(finished = Moved.FAILED !in results, changed = placed > 0)
    }

    /**
     * Moves the title folders named [titles] from the source folder [from] into the one at [target] under [root],
     * each by [merge], and leaves every other title where it is: what a renamed source does with a folder another
     * source still reads from, for both types. False while any title is left to move (a listing that failed, a
     * failed copy, a folder it could not make, the free-space floor), so the caller keeps the rename unrecorded and a
     * later launch moves the rest: a recorded rename would hide what is left from the renamed source for good. Every
     * lookup reads a trusted listing, since a picked folder answers a failed query as absent.
     */
    fun moveTitles(
        context: Context,
        root: UniFile,
        from: UniFile,
        target: String,
        titles: Collection<String>,
    ): Boolean {
        val into = root.folderMade(context, target) ?: return false
        val listed = from.listOrNull(context) ?: return false
        return titles.distinct().map { name ->
            val title = listed.folderRecovering(name)?.takeIf { it.isDirectory } ?: return@map true
            val twin = into.folderMade(context, name) ?: return@map false
            merge(context, from = title, into = twin).finished
        }.all { it }
    }

    /**
     * This folder's subfolder [name], made by [createNew] when a trusted listing shows it absent, since a lenient
     * lookup that failed would have the provider make "name (1)" beside it. Null when either cannot be trusted.
     */
    private fun UniFile.folderMade(context: Context, name: String): UniFile? {
        val listed = listOrNull(context) ?: return null
        listed.folderRecovering(name)?.let { return it.takeIf { it.isDirectory } }
        return runCatching { createNew(context, name, directory = true) }
            .onFailure { logcat(LogPriority.WARN, it) { "Could not make $name in ${this.name}" } }
            .getOrNull()
    }

    private enum class Moved { PLACED, LEFT, EMPTY, FAILED }

    private fun move(context: Context, chapter: UniFile, into: UniFile): Moved {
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
        if (!chapter.retireMoved(copy)) logcat(LogPriority.WARN) { "Merged $name, but its old copy still stands" }
        return Moved.PLACED
    }

    private fun sizeOf(file: UniFile): Long =
        if (file.isDirectory) file.listFiles().orEmpty().sumOf(::sizeOf) else file.length()
}
