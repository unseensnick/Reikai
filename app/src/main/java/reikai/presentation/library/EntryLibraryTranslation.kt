package reikai.presentation.library

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import reikai.domain.entry.EntryId
import reikai.domain.library.ContentType
import reikai.novel.translate.Billing
import reikai.novel.translate.TranslationActions

/**
 * The library's Translate over one content type's chapters, for manga and novels alike. A merged series' members
 * share its translation switch, and the queuing and deleting run on [appScope], outliving the library screen.
 */
class EntryLibraryTranslation<C>(
    private val type: ContentType,
    private val actions: TranslationActions,
    private val appScope: CoroutineScope,
    /** Every member of the merged series these rows stand for. */
    private val members: (ids: List<Long>) -> List<Long>,
    private val offered: () -> Boolean,
    /** What would charge for these chapters, null when nothing does. */
    private val billed: () -> Billing?,
    /** The series' chapters on the device, then the rest. */
    private val chapters: suspend (ids: List<Long>) -> Pair<List<C>, List<C>>,
    private val queue: suspend (picked: List<C>, members: List<Long>) -> Int,
    private val deleteAll: suspend (members: List<Long>) -> Boolean,
) : LibraryTranslation {
    private fun ownIds(entries: Set<EntryId>) = entries.filter { it.contentType == type }.map { it.rawId }

    override val billing get() = billed()
    override val isOn get() = offered()
    override val translates get() = actions.hasEngine

    override suspend fun counts(entries: Set<EntryId>) =
        chapters(ownIds(entries)).let { (onDevice, rest) -> TranslateCounts(onDevice.size, rest.size) }

    override fun translate(entries: Set<EntryId>, all: Boolean, onQueued: (Int) -> Unit) {
        val ids = members(ownIds(entries))
        appScope.launch {
            val (onDevice, rest) = chapters(ownIds(entries))
            onQueued(queue(if (all) onDevice + rest else onDevice, ids))
        }
    }

    override fun deleteTranslations(entries: Set<EntryId>) {
        val ids = members(ownIds(entries))
        appScope.launch { val _ = deleteAll(ids) }
    }
}
