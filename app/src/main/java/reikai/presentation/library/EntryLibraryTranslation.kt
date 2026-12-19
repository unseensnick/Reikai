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

/**
 * The library's Translate over one content type's chapters, for manga and novels alike. A merged series' members
 * share its translation switch, and the queuing and deleting run on [appScope], outliving the library screen.
 */
class EntryLibraryTranslation(
    private val type: StoredType,
    private val actions: TranslationActions,
    private val appScope: CoroutineScope,
    /** Every member of the merged series these rows stand for. */
    private val members: (ids: List<Long>) -> List<Long>,
) : LibraryTranslation {
    private fun ownIds(entries: Set<EntryId>) = entries.filter { it.storedType == type }.map { it.rawId }

    override val billing get() = actions.billing(type)
    override val isOn get() = actions.isOn
    override val translates get() = actions.hasEngine

    override suspend fun counts(entries: Set<EntryId>) =
        actions.chapters(type, ownIds(entries)).let { TranslateCounts(it.downloaded.size, it.notDownloaded.size) }

    override fun translate(entries: Set<EntryId>, all: Boolean, agreed: Payees?, onQueued: (Int) -> Unit) {
        val ids = members(ownIds(entries))
        appScope.launch {
            val split = actions.chapters(type, ownIds(entries))
            val picked = if (all) split.downloaded + split.notDownloaded else split.downloaded
            onQueued(actions.translate(type, picked, ids, agreed))
        }
    }

    override fun deleteTranslations(entries: Set<EntryId>, onFailed: () -> Unit) {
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
