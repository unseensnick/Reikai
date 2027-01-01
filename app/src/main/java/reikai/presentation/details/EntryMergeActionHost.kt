package reikai.presentation.details

import android.content.Context
import androidx.compose.material3.SnackbarHostState
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import reikai.data.local.CombineLocalVolumes
import reikai.data.local.LocalMoveResult
import reikai.domain.library.EntryLibraryRemoval
import reikai.domain.merge.MergeManager
import reikai.presentation.components.reportVolumeMove
import reikai.presentation.components.showUndo
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.i18n.MR

/**
 * The shared source split / remove / reorder actions for a merged entry's details screen, so the
 * snackbar-with-undo logic both details models run lives in one place. The per-type parts are the
 * type's [removal] and its [offerToDeleteDownloads]. Handing each member its own tracker copy is NOT
 * here; [MergeManager] does it on every path that breaks a group up. [anchorId] is a getter, not a
 * captured value, because the novel model resolves its anchor after construction. The chip switch is
 * [EntryMergeGroupHost.selectSource]; showManageSourcesDialog stays out, since its bodies diverge.
 */
class EntryMergeActionHost(
    private val scope: CoroutineScope,
    // Runs every write, so leaving the screen part way never leaves one half done
    private val appScope: CoroutineScope,
    private val snackbarHostState: SnackbarHostState,
    private val context: Context,
    private val group: EntryMergeGroupHost,
    private val anchorId: () -> Long,
    private val mergeManager: MergeManager,
    private val dismissDialog: () -> Unit,
    private val removal: EntryLibraryRemoval,
    private val offerToDeleteDownloads: suspend (removedIds: List<Long>) -> Unit,
    private val volumes: CombineLocalVolumes,
) {

    /** Persist a manage-sources drag as the group's source order, then re-read the group: a fresh array
     *  re-emits the list, whose stitch the new ranking has made stale, so it is rebuilt on the new trunk. */
    fun reorderSources(orderedIds: List<Long>) {
        scope.launch {
            lasting { mergeManager.setSourceOrder(orderedIds) }
            reread()
        }
    }

    /** Re-reads the group after a change to its stitch that no chapter row shows, so the list renders it. */
    suspend fun reread() = withIOContext { group.refresh(anchorId()) }

    /** Clear the per-group source-order override (back to the global ranking) and re-read the group,
     *  which rebuilds its stitch on the global ranking. */
    fun resetSourceOrder() {
        dismissDialog()
        scope.launch {
            lasting { mergeManager.clearSourceOrder(anchorId()) }
            reread()
        }
    }

    /**
     * Split [targetIds] out of the merge group, with an Undo that re-merges the prior group. Selecting
     * every source dissolves the whole group (each entry becomes standalone, still in the library). The
     * split sources stay favorited.
     */
    fun splitSources(targetIds: List<Long>) {
        if (targetIds.isEmpty()) return
        dismissDialog()
        scope.launch {
            val snapshot = lasting {
                // Read the group BEFORE splitting it: splitting a pair deletes the group row, and with it
                // the per-group ranking an undo has to put back. Re-merging can only recover the members.
                mergeManager.captureGroup(anchorId()).also { mergeManager.removeFromGroup(targetIds) }
            }
            // Re-read: when the user splits the anchor's own source, the anchor is no longer in the group.
            withIOContext { group.refresh(anchorId()) }
            if (undoRequested(MR.strings.merge_sources_split)) {
                lasting { mergeManager.restoreGroup(snapshot) }
                withIOContext { group.refresh(anchorId()) }
            }
        }
    }

    /**
     * Split [targetIds] out and take them out of the library, with an Undo that puts both back. Covers
     * and the downloads offer wait for the Undo window to close, as nothing is deleted while it can still
     * be undone; leaving the screen closes it.
     */
    fun removeSourcesFromLibrary(targetIds: List<Long>) {
        if (targetIds.isEmpty()) return
        dismissDialog()
        scope.launch {
            val removed = appScope.async {
                // Captured before the split, for the same reason as splitSources.
                val snapshot = mergeManager.captureGroup(anchorId())
                val hidden = removal.hiddenWith(targetIds)
                mergeManager.removeFromGroup(targetIds)
                // Taken out only AFTER the split, and never in parallel with it: the split hands each member
                // its own copy of the group's shared tracker binding, and that hand-out skips non-favorites.
                Triple(snapshot, removal.takeOut(targetIds), hidden)
            }
            var undone = false
            var finishing: Job? = null
            try {
                removed.await()
                // Re-read, for the same reason as splitSources: removing the anchor's own source leaves it
                // ungrouped, and the survivors are the entries the user is NOT looking at.
                withIOContext { group.refresh(anchorId()) }
                undone = undoRequested(MR.strings.merge_sources_removed)
            } finally {
                // Leaving the screen cancels these waits but not the removal, so its finish (covers, a local
                // source's handback) waits for the removal on the app scope too.
                if (!undone) {
                    finishing = appScope.launch {
                        runCatching { removed.await() }
                            .onSuccess { (_, joined, _) -> removal.finish(joined.keys.toList()) }
                    }
                }
            }
            val (snapshot, joined, hidden) = removed.await()
            if (undone) {
                val restored = lasting {
                    mergeManager.restoreGroup(snapshot)
                    // A failed write leaves them out, so the removal is finished as one that stood.
                    removal.restore(joined, hidden).also { if (!it) removal.finish(joined.keys.toList()) }
                }
                withIOContext { group.refresh(anchorId()) }
                if (!restored) context.toast(MR.strings.merge_sources_restore_failed)
            } else {
                finishing?.join()
                withIOContext { offerToDeleteDownloads(joined.keys.toList()) }
            }
        }
    }

    /**
     * Turns a merge of local series into one series with volumes: the group dissolves and the screen's own
     * entry takes the others in as its volumes. Undo moves them back out and merges the group again.
     */
    fun combineAsVolumes() {
        val related = group.relatedIds
        dismissDialog()
        scope.launch {
            val anchor = anchorId()
            val contentType = removal.storedType
            // Dissolving, combining and merging again after a failed combine run as one step on the app scope,
            // so leaving the screen part way never leaves the merge dissolved with nothing combined.
            val combining = appScope.async {
                val series = volumes.series(contentType, related.toList())
                val kept = series.firstOrNull { it.id == anchor } ?: return@async null
                val snapshot = mergeManager.captureGroup(anchor)
                mergeManager.removeFromGroup(related.toList())
                val move = volumes.combine(contentType, kept, series - kept)
                if (move.result is LocalMoveResult.Failed) mergeManager.restoreGroup(snapshot)
                Triple(kept, snapshot, move)
            }
            var reporting = false
            val (kept, snapshot, move) = try {
                val combined = combining.await() ?: return@launch
                withIOContext { group.refresh(anchor) }
                reporting = true
                combined
            } finally {
                // Closed before its Undo could show, the screen reports nothing, so the move's tidy runs from here.
                if (!reporting) {
                    val _ = appScope.launch { runCatching { combining.await() }.onSuccess { it?.third?.finish() } }
                }
            }
            val message = context.stringResource(MR.strings.local_volumes_combined, kept.title)
            if (!snackbarHostState.reportVolumeMove(context, move, message) && move.result is LocalMoveResult.Moved) {
                lasting { mergeManager.restoreGroup(snapshot) }
                withIOContext { group.refresh(anchor) }
            }
        }
    }

    /** Remove the whole merge group from the library at once (Manage Sources "Remove all"). */
    fun removeAllSourcesFromLibrary() = removeSourcesFromLibrary(group.relatedIds.toList())

    // A write a closed screen must not cut off runs on the app scope, and the screen only waits for it.
    private suspend fun <T> lasting(write: suspend () -> T): T = appScope.async { write() }.await()

    private suspend fun undoRequested(message: StringResource): Boolean =
        snackbarHostState.showUndo(context, context.stringResource(message))
}
