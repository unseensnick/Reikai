package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.manga.groupFlags
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.downloadedChapterIds
import reikai.domain.novel.interactor.GetNextNovelChapter
import reikai.domain.novel.interactor.SetNovelViewerFlags
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.ownersOf
import reikai.novel.download.NovelDownloadCache
import reikai.translate.ChapterTranslationResult.Original
import reikai.translate.ChapterTranslationResult.Reason
import reikai.translate.engine.EngineRole
import reikai.translate.engine.TranslationResult.ErrorCode

/** Novel chapters in the queue and the translation actions: each prepared as the reader prepares it ([PreparedChapters]). */
@Inject
@SingleIn(AppScope::class)
class NovelQueueSubject(
    private val chapters: NovelChapterRepository,
    private val prepared: PreparedChapters,
    private val service: ChapterTranslationService,
    private val novels: NovelRepository,
    private val setFlags: SetNovelViewerFlags,
    private val downloads: NovelDownloadCache,
    private val groupChapters: GetNextNovelChapter,
) : QueueSubject {

    override val type = StoredType.NOVELS

    override val roles = EngineRole.TEXT_WITH_BACKUP

    override val offered = true

    override suspend fun plan(entry: QueueEntry): QueuePlan {
        val chapter = chapters.getById(entry.chapterId) ?: return QueuePlan.Done
        return when (val planned = service.plan(chapter, prepared.of(chapter))) {
            is ChapterTranslationService.Planned.Job -> QueuePlan.Run(roles) { caller ->
                service.run(planned, caller).toOutcome()
            }
            is ChapterTranslationService.Planned.Skip ->
                if (planned.status == DOWNLOADING) QueuePlan.Held(HoldReason.MODELS) else QueuePlan.Done
        }
    }

    override suspend fun switchOn(seriesIds: Collection<Long>) {
        novels.getByIds(seriesIds.distinct())
            .filter { !service.translates(it.viewerFlags) }
            .forEach { setFlags.awaitSetTranslation(it.id, true) }
    }

    override suspend fun series(seriesIds: Collection<Long>) = novels.getByIds(seriesIds.distinct())
        .associate { it.id to TranslatedSeries(EntryId.Novel(it.id), it.source, it.url) }

    // A merged series gives its one unified list, as its details page and its Download do, so a chapter two sources
    // carry is counted and translated once; a row reads as downloaded when any copy of it is
    override suspend fun chapters(seriesIds: Collection<Long>): Split {
        val shown = mutableListOf<NovelChapter>()
        val onDisk = mutableSetOf<Long>()
        seriesIds.forEach { id ->
            val group = groupChapters.groupChapters(id)
            val owners = novels.ownersOf(group.pooledChapters)
            shown += group.chapters
            onDisk += group.groupFlags { downloads.downloadedChapterIds(it, owners) }.downloadedIds
        }
        return shown.partition { it.id in onDisk }
            .let { (on, off) -> Split(on.map { it.toPicked() }, off.map { it.toPicked() }) }
    }

    override suspend fun allChapters(seriesIds: Collection<Long>) =
        chapters.getByNovelIds(seriesIds.toList()).values.flatten().map { it.toPicked() }

    private companion object {
        val DOWNLOADING = TranslationStatus.Original(TranslationStatus.Reason.DOWNLOADING)
    }
}

fun NovelChapter.toPicked() = PickedChapter(id, novelId, sourceOrder, name, url)

/** How a novel chapter's run ends in the queue. */
internal fun ChapterTranslationResult.toOutcome(): ChapterOutcome {
    if (this !is Original) return ChapterOutcome.Done
    return when (reason) {
        // A chapter left partly unanswered failed the same way an unreadable answer does
        Reason.ENGINE_FAILED -> ChapterOutcome.Failed(error ?: ErrorCode.UNKNOWN)
        Reason.INCOMPLETE -> ChapterOutcome.Failed(error ?: ErrorCode.BAD_ANSWER)
        Reason.SETTINGS_CHANGED -> ChapterOutcome.SettingsChanged
        Reason.STOPPED -> ChapterOutcome.Stopped
        Reason.NOT_ASKED -> ChapterOutcome.Done
    }
}
