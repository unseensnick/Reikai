package reikai.novel.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.entry.EntryId
import reikai.domain.novel.NovelChapterRepository

/** The background queue's chapters, prepared as the reader prepares them ([PreparedChapters]). */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class QueueChapterSpecs(
    private val chapters: NovelChapterRepository,
    private val prepared: PreparedChapters,
    private val service: ChapterTranslationService,
) : ChapterSpecs {

    override fun settingsVersion(task: TranslationTask): Long = service.settingsVersion(task.series)

    override suspend fun planFor(task: TranslationTask): QueuePlan {
        // The queue takes novel chapters only ([TranslationQueue.enqueue]), so a task is always a novel's
        check(task.series is EntryId.Novel) { "The translation queue holds a manga task" }
        // Held rather than dropped while translation is off, so switching it on again resumes the queue
        if (!service.isOn) return QueuePlan.Wait
        val chapter = chapters.getById(task.chapterId) ?: return QueuePlan.Done
        return when (val planned = service.plan(chapter, prepared.of(chapter))) {
            is ChapterTranslationService.Planned.Job -> QueuePlan.Translate(planned.spec)
            is ChapterTranslationService.Planned.Skip ->
                if (planned.status == DOWNLOADING) QueuePlan.Wait else QueuePlan.Done
        }
    }

    private companion object {
        val DOWNLOADING = TranslationStatus.Original(TranslationStatus.Reason.DOWNLOADING)
    }
}
