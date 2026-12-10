package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.translate.TranslationPlanning.PageReaderSetup
import reikai.translate.engine.EngineRole
import reikai.translate.engine.EngineSelection

/**
 * What the details page and the library do with chapters a user picked, for either content type through its
 * [QueueSubject]: queue them, translate them again, or delete their translation. Queuing turns a series that would
 * not translate to its own Translate first, since the queue skips a series shown as its original and the tap already
 * said which the user wants.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationActions(
    private val queue: TranslationQueue,
    private val service: ChapterTranslationService,
    private val engines: EngineSelection,
    private val planning: TranslationPlanning,
    subjects: List<QueueSubject>,
) {
    private val subjects = subjects.associateBy { it.type }

    /** Whether translation is switched on; while off nothing here is offered, not even deleting. */
    val isOn: Boolean get() = service.isOn

    /** Whether an engine is set up, without which only deleting a translation is offered. */
    val hasEngine: Boolean get() = engines.inUse() != null

    /** Whether [type]'s chapters are offered for translating. */
    fun offers(type: StoredType): Boolean = isOn && subject(type).offered

    /**
     * What would charge for translating [type]'s chapters, and whether Check page readings may read some bubbles
     * again on a page reader that charges, a request each; null when nothing charges.
     */
    fun billing(type: StoredType): Billing? {
        val roles = subject(type).roles
        val engine = engines.billing(roles) ?: return null
        val reader = if (EngineRole.IMAGE_READER in roles) planning.global().manga.reader else null
        val rereads = reader is PageReaderSetup.Engine && reader.checks != PageReaderSetup.Checks.OFF &&
            reader.selected.engine.chargesPerUse
        return Billing(engine.name, rereads)
    }

    /** [seriesIds]' chapters of [type] a Translate offers, split by whether they are on the device. */
    suspend fun chapters(type: StoredType, seriesIds: Collection<Long>): Split = subject(type).chapters(seriesIds)

    /**
     * Queues [picked], first turning on translation for every series in [members] that would not translate; a merged
     * series passes all its members, which share the switch. Returns how many chapters were added.
     */
    suspend fun translate(type: StoredType, picked: List<PickedChapter>, members: Collection<Long>): Int {
        if (picked.isEmpty()) return 0
        subject(type).switchOn(members)
        return picked.groupBy { it.seriesId }.entries.sumOf { (seriesId, own) ->
            queue.enqueue(EntryId.of(type, seriesId), own.map { it.id to it.sourceOrder }, asked = true)
        }
    }

    /**
     * Queues [picked] to be translated anew. Nothing kept is deleted first: a new epoch makes every kept answer miss,
     * and a part's file is replaced only once its new one is whole, so a run that fails loses nothing paid for.
     */
    suspend fun translateAgain(type: StoredType, picked: List<PickedChapter>, members: Collection<Long>): Int {
        service.renew(locate(type, picked))
        return translate(type, picked, members)
    }

    /** Deletes [picked]'s translations, taking them off the queue too; false when a file could not be deleted. */
    suspend fun delete(type: StoredType, picked: List<PickedChapter>): Boolean {
        queue.dequeue(picked.map { ChapterKey(type, it.id) })
        return service.forgetTranslated(locate(type, picked))
    }

    /** Deletes every translation [seriesIds]' chapters have. */
    suspend fun deleteAll(type: StoredType, seriesIds: Collection<Long>): Boolean =
        delete(type, subject(type).allChapters(seriesIds.distinct()))

    private fun subject(type: StoredType) = subjects.getValue(type)

    private suspend fun locate(type: StoredType, picked: List<PickedChapter>): List<TranslatedChapter> {
        if (picked.isEmpty()) return emptyList()
        val series = subject(type).series(picked.map { it.seriesId })
        return picked.mapNotNull { chapter ->
            series[chapter.seriesId]?.let {
                it.chapter(chapter.id, chapter.name, chapter.url)
            }
        }
    }
}

/** The [engine] that charges for a translation, and whether Check page readings may add requests of its own on it. */
data class Billing(val engine: String, val rereads: Boolean = false)
