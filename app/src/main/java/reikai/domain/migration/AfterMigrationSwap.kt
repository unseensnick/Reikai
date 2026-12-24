package reikai.domain.migration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import logcat.LogPriority
import reikai.domain.entry.EntryId
import reikai.domain.track.source.SourceTrackerDispatcher
import tachiyomi.core.common.util.system.logcat

/**
 * What a migration of either type does once the library swap has committed. The entry has moved by then, so a
 * step that fails is only logged and a stop waits for the rest: failing the row would offer a Retry that
 * migrates an entry which is no longer there. [deleteDownloads], null when not asked for, runs last, so a
 * migration that fails or is stopped before the swap leaves the original its downloads.
 */
suspend fun SourceTrackerDispatcher.afterMigrationSwap(
    from: EntryId,
    to: EntryId,
    replace: Boolean,
    carriedChapters: Boolean,
    fileCategories: suspend () -> Unit,
    deleteDownloads: (suspend () -> Unit)?,
) = withContext(NonCancellable) {
    listOfNotNull(fileCategories, { migrated(from, to, replace, carriedChapters) }, deleteDownloads).forEach { step ->
        try {
            step()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "A step after the migration swap failed" }
        }
    }
}
