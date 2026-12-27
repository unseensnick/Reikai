package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import logcat.LogPriority
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.domain.merge.MergeScope
import reikai.domain.translate.TranslationPreferences
import reikai.translate.TranslationPlanning.PageReaderSetup
import reikai.translate.engine.EngineRole
import tachiyomi.core.common.util.system.logcat

/** How a Clear or Delete ended. */
enum class Deletion {
    WHOLE,

    /** Something stored could not be deleted. */
    PARTLY,

    /** Nothing was deleted: the saved queue still holds the taps it ends, which an app killed next would pay on. */
    NOT_SAVED,
}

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
    private val planning: TranslationPlanning,
    private val preferences: TranslationPreferences,
    subjects: List<QueueSubject>,
) {
    private val subjects = subjects.associateBy { it.type }

    /** Above how many chapters a tap's Translate asks first, whatever charges; 0 never. */
    val askAbove: Int get() = preferences.askAboveChapters().get()

    /** Whether translation is switched on; while off nothing here is offered, not even deleting. */
    val isOn: Boolean get() = service.isOn

    /**
     * What would charge for translating [type]'s chapters, and whether Check page readings may read some bubbles
     * again on a page reader that charges, a request each; null when nothing charges.
     */
    fun billing(type: StoredType): Billing? {
        val roles = subject(type).roles
        val setup = planning.global()
        val billed = setup.billed(roles) ?: return null
        val reader = setup.manga.reader.takeIf { EngineRole.IMAGE_READER in roles }
        val rereads = reader is PageReaderSetup.Engine && reader.checks != PageReaderSetup.Checks.OFF &&
            reader.selected.charges
        return billed.copy(rereads = rereads)
    }

    /**
     * [billing] for a Translate or an export of [picked], as a reader in [scope] opens them. Null too where each is
     * translated whole: it stays as it is whichever engine is picked since, and only asking for it again pays anew.
     */
    suspend fun billing(type: StoredType, picked: List<PickedChapter>, scope: MergeScope = MergeScope.Group): Billing? =
        billing(type)?.takeIf { service.unfinished(locate(type, translatedIn(type, picked, scope))).isNotEmpty() }

    /** [seriesIds]' chapters of [type] a Translate offers, split by whether they are on the device. */
    suspend fun chapters(type: StoredType, seriesIds: Collection<Long>): Split = subject(type).chapters(seriesIds)

    /**
     * Queues [picked], first turning on translation for every series in [members] that would not translate; a merged
     * series passes all its members, which share the switch. Each is queued as a reader in [scope] opens it
     * ([QueueSubject.translatedAs]), so the queue, the run and an open reader name one chapter. [agreed] is the
     * engine the user was asked about and agreed to pay ([billing]), null when nothing was asked: only it may charge
     * for them. Returns how many chapters were added.
     */
    suspend fun translate(
        type: StoredType,
        picked: List<PickedChapter>,
        members: Collection<Long>,
        agreed: Payees?,
        scope: MergeScope = MergeScope.Group,
    ): Int {
        if (picked.isEmpty()) return 0
        subject(type).switchOn(members)
        val queued = translatedIn(type, picked, scope)
        // A source chip's tap is for that source's copy, whichever one a merged row is read from when it runs
        val ownCopy = scope == MergeScope.Source
        return queued.groupBy { it.seriesId }.entries.sumOf { (seriesId, own) ->
            queue.enqueue(EntryId.of(type, seriesId), own.map { it.id to it.sourceOrder }, tap = true, agreed, ownCopy)
        }
    }

    /**
     * Queues [picked] to be translated anew, marked first ([ChapterTranslationService.renew]): nothing is deleted, and
     * each old answer is kept until a new one replaces it.
     */
    suspend fun translateAgain(
        type: StoredType,
        picked: List<PickedChapter>,
        members: Collection<Long>,
        agreed: Payees?,
        scope: MergeScope = MergeScope.Group,
    ): Int {
        service.renew(locate(type, withCopies(type, picked, scope)))
        return translate(type, picked, members, agreed, scope)
    }

    /** Deletes [picked]'s translations, taking them off the queue too. */
    suspend fun delete(type: StoredType, picked: List<PickedChapter>, scope: MergeScope = MergeScope.Group): Deletion =
        forget(type, picked) { withCopies(type, picked, scope) }

    /**
     * Retranslate this series: Translate again for every chapter of [series] under one mark ([TranslationStorage.renew]),
     * so each is asked anew as it is opened or queued, its old answers kept until new ones replace them.
     */
    suspend fun retranslate(series: EntryId) =
        service.renew(locate(series.storedType, subject(series.storedType).allChapters(listOf(series.rawId))))

    /** Deletes every translation [seriesIds]' chapters have; every copy is among them already. */
    suspend fun deleteAll(type: StoredType, seriesIds: Collection<Long>): Deletion =
        forget(type) { subject(type).allChapters(seriesIds.distinct()) }

    /** Clear translations: deletes every stored one, ending every tap that paid. */
    suspend fun clear(): Deletion = deletion {
        queue.endTaps()
        if (queue.saveNow()) service.clearTranslated() else null
    }

    // [known] leave the queue before [find] looks for the rest, which can wait for sources to load, or the queue would
    // go on paying for a chapter being deleted
    private suspend fun forget(
        type: StoredType,
        known: List<PickedChapter> = emptyList(),
        find: suspend () -> List<PickedChapter>,
    ): Deletion = deletion {
        suspend fun dequeue(chapters: List<PickedChapter>) = queue.dequeue(chapters.map { ChapterKey(type, it.id) })
        dequeue(known)
        val chapters = find()
        dequeue(chapters)
        if (queue.saveNow()) service.forgetTranslated(locate(type, chapters)) else null
    }

    // [delete] says whether every file went, null where nothing was tried; one that throws may have deleted some
    private suspend fun deletion(delete: suspend () -> Boolean?): Deletion = try {
        when (delete()) {
            true -> Deletion.WHOLE
            false -> Deletion.PARTLY
            null -> Deletion.NOT_SAVED
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logcat(LogPriority.ERROR, e) { "Deleting translations failed" }
        Deletion.PARTLY
    }

    /**
     * Each of [picked] as a reader in [scope] opens it, which is where its translation is kept: what Translate queues
     * and Export translated pages writes. A source chip's reader opens the row's own copy, so there it is itself.
     */
    suspend fun translatedIn(type: StoredType, picked: List<PickedChapter>, scope: MergeScope): List<PickedChapter> =
        if (scope == MergeScope.Group) subject(type).translatedAs(picked) else picked

    // A row and the copy it is translated as in [scope], which may differ, since a translation may be kept under either
    private suspend fun withCopies(type: StoredType, picked: List<PickedChapter>, scope: MergeScope) =
        (picked + translatedIn(type, picked, scope)).distinctBy { it.id }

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

/**
 * The [engine] that charges for a translation as the ask names it, the [payees] a tap on that ask agrees to, and
 * whether Check page readings may add requests of its own on it.
 */
data class Billing(val engine: String, val payees: Payees, val rereads: Boolean = false)
