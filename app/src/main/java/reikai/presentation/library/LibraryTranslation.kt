package reikai.presentation.library

import dev.icerock.moko.resources.StringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.presentation.translate.deleteFailure
import reikai.presentation.translate.outliving
import reikai.translate.Billing
import reikai.translate.Payees
import reikai.translate.TranslationActions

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

    /** Whether translation is switched on; while off nothing here is offered, not even deleting. */
    val isOn get() = actions.isOn

    /**
     * How many chapters of [entries] a Translate takes, and what bills, null where nothing does. Whether they are all
     * translated already is not read: over a library's selection that is a folder and a query for each series.
     */
    suspend fun offered(entries: Set<EntryId>): Pair<TranslateCounts, Billing?> {
        val split = actions.chapters(type, ownIds(entries))
        return TranslateCounts(split.downloaded.size, split.notDownloaded.size) to actions.billing(type)
    }

    /**
     * Queues [entries]' downloaded chapters, or every chapter with [all], agreeing to pay the engine the dialog named
     * ([agreed], null when none), which alone may charge for them. [onQueued] is told how many, null where it failed.
     */
    fun translate(entries: Set<EntryId>, all: Boolean, agreed: Payees?, onQueued: (Int?) -> Unit) {
        val ids = members(ownIds(entries))
        appScope.launch {
            val added = appScope.outliving {
                val split = actions.chapters(type, ownIds(entries))
                val picked = if (all) split.downloaded + split.notDownloaded else split.downloaded
                actions.translate(type, picked, ids, agreed)
            }
            onQueued(added)
        }
    }

    /** Deletes every translation [entries]' chapters have, handing [onFailed] what to say when any stays. */
    fun deleteTranslations(entries: Set<EntryId>, onFailed: (StringResource) -> Unit) {
        val ids = members(ownIds(entries))
        appScope.launch { deleteFailure(appScope.outliving { actions.deleteAll(type, ids) })?.let(onFailed) }
    }
}
