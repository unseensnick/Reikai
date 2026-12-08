package reikai.novel.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.entry.EntryId
import reikai.domain.novel.NovelChapterRepository
import reikai.translate.page.MangaQueueSpecs

/** The background queue's chapters: a novel's prepared as the reader prepares it ([PreparedChapters]), a manga's pages. */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class QueueChapterSpecs(
    private val chapters: NovelChapterRepository,
    private val prepared: PreparedChapters,
    private val service: ChapterTranslationService,
    private val manga: MangaQueueSpecs,
) : ChapterSpecs {

    override fun settingsVersion(task: TranslationTask): Long = service.settingsVersion(task.series)

    override fun charges(task: TranslationTask): Boolean =
        if (task.series is EntryId.Manga) manga.charges() else service.paid

    override suspend fun planFor(task: TranslationTask): QueuePlan {
        if (task.series is EntryId.Manga) return manga.planFor(task)
        // Held rather than dropped while translation is off, or while the engine charges for a chapter nobody asked
        // for, so switching back resumes the queue
        if (!service.isOn || (!task.asked && service.paid)) return QueuePlan.Wait
        val chapter = chapters.getById(task.chapterId) ?: return QueuePlan.Done
        return when (val planned = service.plan(chapter, prepared.of(chapter))) {
            is ChapterTranslationService.Planned.Job -> QueuePlan.Translate { caller -> service.run(planned, caller) }
            is ChapterTranslationService.Planned.Skip ->
                if (planned.status == DOWNLOADING) QueuePlan.Wait else QueuePlan.Done
        }
    }

    private companion object {
        val DOWNLOADING = TranslationStatus.Original(TranslationStatus.Reason.DOWNLOADING)
    }
}
