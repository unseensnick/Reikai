package reikai.presentation.library

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import logcat.LogPriority
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.translate.Payees
import reikai.translate.TranslationActions
import tachiyomi.core.common.util.system.logcat

/** How many of the selection's chapters are downloaded and how many are not, for the Translate dialog. */
data class TranslateCounts(val downloaded: Int, val notDownloaded: Int)

/**
 * The library's Translate over one content type's chapters, for manga and novels alike. Each verb takes the entries to
 * act on and expands a merged series to its members, who share its translation switch; the queuing and deleting run on
 * [appScope], outliving the library screen.
 */
class LibraryTranslation(
    private val type: StoredType,
    private val actions: TranslationActions,
    private val appScope: CoroutineScope,
    /** Every member of the merged series these rows stand for. */
    private val members: (ids: List<Long>) -> List<Long>,
) {
    private fun ownIds(entries: Set<EntryId>) = entries.filter { it.storedType == type }.map { it.rawId }

    /** What bills for what it translates now, null for a free engine or none. */
    val billing get() = actions.billing(type)

    /** Whether translation is switched on; while off nothing here is offered, not even deleting. */
    val isOn get() = actions.isOn

    suspend fun counts(entries: Set<EntryId>) =
        actions.chapters(type, ownIds(entries)).let { TranslateCounts(it.downloaded.size, it.notDownloaded.size) }

    /**
     * Queues [entries]' downloaded chapters, or every chapter with [all], agreeing to pay the engine the dialog named
     * ([agreed], null when none), which alone may charge for them.
     */
    fun translate(entries: Set<EntryId>, all: Boolean, agreed: Payees?, onQueued: (Int) -> Unit) {
        val ids = members(ownIds(entries))
        appScope.launch {
            val split = actions.chapters(type, ownIds(entries))
            val picked = if (all) split.downloaded + split.notDownloaded else split.downloaded
            onQueued(actions.translate(type, picked, ids, agreed))
        }
    }

    /** Deletes every translation [entries]' chapters have, calling [onFailed] when a file could not be deleted. */
    fun deleteTranslations(entries: Set<EntryId>, onFailed: () -> Unit) {
        val ids = members(ownIds(entries))
        appScope.launch {
            // A delete that throws is reported as one that failed, as the details page reports it
            val deleted = try {
                actions.deleteAll(type, ids)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Deleting a series' translations failed" }
                false
            }
            if (!deleted) onFailed()
        }
    }
}
