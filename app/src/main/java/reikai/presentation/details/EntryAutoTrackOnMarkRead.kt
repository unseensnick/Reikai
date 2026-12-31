package reikai.presentation.details

import android.content.Context
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import eu.kanade.domain.track.model.AutoTrackState
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import logcat.LogPriority
import reikai.domain.track.ChapterPushOutcome
import reikai.domain.track.ConfirmChapterUpdate
import reikai.presentation.track.trackerFailuresMessage
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR

/**
 * Marks chapters read or unread from an entry's details list and then pushes progress to its trackers,
 * for both content types. Refreshes first, so the ask / always decision is made against current values.
 *
 * The per-type halves come in as lambdas, since manga and novel tracks live in different tables. Both
 * [refresh] and [pushProgress] read the whole merge group, so a tracker bound on one source
 * still advances when a chapter of a sibling source is read.
 */
class EntryAutoTrackOnMarkRead<C>(
    private val appScope: CoroutineScope,
    private val context: Context,
    private val snackbarHostState: SnackbarHostState,
    private val trackerManager: TrackerManager,
    private val trackPreferences: TrackPreferences,
    private val expandToGroup: suspend (chapters: List<C>) -> List<C>,
    // Whether the write landed, which a tracker push rests on.
    private val writeRead: suspend (chapters: List<C>, read: Boolean) -> Boolean,
    // The entry a chapter is of, and those whose trackers one push reaches, which sharing switched off makes one each
    private val ownerOf: (C) -> Long,
    private val trackedWith: suspend (entryId: Long) -> List<Long>,
    // Trunk numbers for shared services. The push also checks source numbers for server trackers.
    private val trackedNumbers: suspend (List<C>) -> List<Double>,
    private val refresh: suspend (entryId: Long) -> List<Pair<Tracker?, Throwable>>,
    private val pushProgress: suspend (
        entryId: Long,
        chapterNumber: Double,
        chapters: List<C>,
        confirm: ConfirmChapterUpdate,
    ) -> ChapterPushOutcome,
) {

    /**
     * Writes [read] to [chapters] and every merge-group copy of them, then on a read pushes the furthest
     * of [chapters] themselves. Never the copies: a sibling source numbers its copy of a chapter its own
     * way, and a higher number set the tracker past what the user marked.
     */
    suspend fun setRead(entryId: Long, chapters: List<C>, read: Boolean) {
        // The read state is written even if the screen closes, the tracking prompt isn't
        var stored = false
        appScope.launch { stored = writeRead(expandToGroup(chapters), read) }.join()
        // Never told of a chapter still unread here: nothing would bring the tracker back
        if (!read || !stored) return
        val together = trackedWith(entryId).toSet()
        val apart = chapters.groupBy { chapter -> ownerOf(chapter).takeIf { it !in together } ?: entryId }
        // At once, so a slow service or an open prompt of one keeps no other from being told
        val failed = supervisorScope {
            apart.map { (id, own) -> async { push(id, own) } }.map { pushing ->
                runCatchingCancellable { pushing.await() }
                    .onFailure { logcat(LogPriority.ERROR, it) { "Trackers of entryId=$entryId could not be told" } }
                    .getOrDefault(emptyList())
            }
        }
        reportFailures(failed.flatten())
    }

    /** Every tracker that failed along the way, at the refresh or at the push. */
    private suspend fun push(entryId: Long, chapters: List<C>): List<Pair<Tracker, Throwable>> {
        if (chapters.isEmpty() || trackerManager.loggedInTrackers().isEmpty()) return emptyList()
        val autoTrackState = trackPreferences.autoUpdateTrackOnMarkRead.get()
        if (autoTrackState == AutoTrackState.NEVER) return emptyList()
        val refreshFailed = refresh(entryId).mapNotNull { (tracker, e) -> tracker?.let { it to e } }
        refreshFailed.forEach { (tracker, e) ->
            logcat(LogPriority.ERROR, e) { "Failed to refresh track data entryId=$entryId for ${tracker.id}" }
        }

        // A source can have an exact number even when the trunk cannot map this release.
        val furthest = trackedNumbers(chapters).filter { it.isFinite() && it > 0 }.maxOrNull() ?: -1.0
        return refreshFailed + pushProgress(entryId, furthest, chapters) { targets ->
            autoTrackState != AutoTrackState.ASK || confirm(targets)
        }.failed
    }

    private suspend fun confirm(targets: List<Pair<Tracker, Double>>): Boolean {
        val byChapter = targets.groupBy({ it.second }, { it.first })
        val only = byChapter.keys.singleOrNull()
        val message = if (only != null && only.toInt().toDouble() == only) {
            context.stringResource(MR.strings.confirm_tracker_update, only.toInt())
        } else {
            val labels = byChapter.entries.joinToString { (number, services) ->
                val exact = number.toBigDecimal().stripTrailingZeros().toPlainString()
                if (only != null) exact else "$exact (${services.joinToString { it.name }})"
            }
            context.stringResource(MR.strings.confirm_tracker_update_exact, labels)
        }
        return snackbarHostState.showSnackbar(
            message = message,
            actionLabel = context.stringResource(MR.strings.action_ok),
            duration = SnackbarDuration.Short,
            withDismissAction = true,
        ) == SnackbarResult.ActionPerformed
    }

    // Upstream toasts "updated" after an Always push and each refresh failure on its own. Here a push that
    // lands says nothing, and one mark shows at most one toast, a tracker failing twice named once.
    private suspend fun reportFailures(failed: List<Pair<Tracker, Throwable>>) {
        val message = context.trackerFailuresMessage(failed) ?: return
        withUIContext { context.toast(message) }
    }
}
