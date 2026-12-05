package reikai.novel.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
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

    override fun settingsVersion(task: TranslationTask): Long = service.settingsVersion(task.novelId)

    override suspend fun specFor(task: TranslationTask): ChapterJobSpec? {
        val chapter = chapters.getById(task.chapterId) ?: return null
        return (service.plan(chapter, prepared.of(chapter)) as? ChapterTranslationService.Planned.Job)?.spec
    }
}
