package reikai.novel.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.downloadedChapterIds
import reikai.domain.novel.interactor.GetNextNovelChapter
import reikai.domain.novel.interactor.SetNovelViewerFlags
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.ownersOf
import reikai.novel.download.NovelDownloadCache
import reikai.novel.translate.engine.EngineSelection

/**
 * What the details page and the library do with chapters a user picked: queue them, translate them again, or delete
 * their translation. Queuing turns a novel that would not translate to its own Translate first, since the queue
 * skips a novel shown as its original and the tap already said which the user wants.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationActions(
    private val queue: TranslationQueue,
    private val service: ChapterTranslationService,
    private val novels: NovelRepository,
    private val chapters: NovelChapterRepository,
    private val setFlags: SetNovelViewerFlags,
    private val downloads: NovelDownloadCache,
    private val engines: EngineSelection,
    private val groupChapters: GetNextNovelChapter,
) {
    /** The engine picked now when it bills for what it translates, which the actions warn about; null otherwise. */
    val billingEngine: String? get() = engines.selected()?.takeIf { it.chargesPerUse }?.name

    /** Whether queuing [count] chapters is asked about first: a billing engine and more than [ASK_ABOVE]. */
    fun asksFirst(count: Int): Boolean = billingEngine != null && count > ASK_ABOVE

    /** Whether translation is switched on; while off nothing here is offered, not even deleting. */
    val isOn: Boolean get() = service.isOn

    /** Whether an engine is set up, without which only deleting a translation is offered. */
    val hasEngine: Boolean get() = engines.inUse() != null

    /**
     * The chapters of the series [seriesIds] name, split by whether they are on the device, for the library's
     * Translate. A merged series gives its one unified list, as its details page and its Download do, so a chapter
     * two sources carry is counted and translated once; a row reads as downloaded when any copy of it is.
     */
    suspend fun chaptersOf(seriesIds: Collection<Long>): Split {
        val shown = mutableListOf<NovelChapter>()
        val onDisk = mutableSetOf<Long>()
        seriesIds.forEach { id ->
            val group = groupChapters.groupChapters(id)
            val owners = novels.ownersOf(group.pooledChapters)
            shown += group.chapters
            onDisk += group.groupFlags { downloads.downloadedChapterIds(it, owners) }.downloadedIds
        }
        return shown.partition { it.id in onDisk }.let { (on, off) -> Split(on, off) }
    }

    class Split(val downloaded: List<NovelChapter>, val notDownloaded: List<NovelChapter>)

    /**
     * Queues [picked], first turning on translation for every novel in [novelIds] that would not translate; a merged
     * series passes all its members, which share the switch. Returns how many chapters were added.
     */
    suspend fun translate(picked: List<NovelChapter>, novelIds: Collection<Long> = picked.map { it.novelId }): Int {
        if (picked.isEmpty()) return 0
        novels.getByIds(novelIds.distinct())
            .filter { !service.translates(it.viewerFlags) }
            .forEach { setFlags.awaitSetTranslation(it.id, true) }
        return picked.groupBy { it.novelId }.entries.sumOf { (novelId, own) ->
            queue.enqueue(EntryId.Novel(novelId), own.map { it.id to it.sourceOrder })
        }
    }

    /** Deletes [picked]'s translations and queues them again. */
    suspend fun retranslate(picked: List<NovelChapter>, novelIds: Collection<Long> = picked.map { it.novelId }): Int {
        val _ = service.forget(picked)
        return translate(picked, novelIds)
    }

    /** Deletes [picked]'s translations, taking them off the queue too; false when a file could not be deleted. */
    suspend fun delete(picked: List<NovelChapter>): Boolean {
        queue.dequeue(picked.map { ChapterKey(StoredType.NOVELS, it.id) })
        return service.forget(picked)
    }

    /** Deletes every translation [novelIds]' chapters have. */
    suspend fun deleteAll(novelIds: Collection<Long>): Boolean =
        delete(chapters.getByNovelIds(novelIds.toList()).values.flatten())

    companion object {
        /** Past this many chapters, a billing engine asks before it starts. */
        const val ASK_ABOVE = 50
    }
}
