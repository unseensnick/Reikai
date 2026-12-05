package reikai.novel.translate

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.NovelRepository
import reikai.novel.download.NovelDownloadManager
import reikai.novel.install.LnPluginInstaller
import reikai.novel.source.NovelChapterTextCache
import reikai.novel.source.NovelChapterTextLoader
import reikai.novel.source.NovelSourceManager

/**
 * The background queue's chapters, read and prepared as the reader prepares them, so a queued chapter makes the
 * same units an open one does and nothing is paid for twice. A loader per task, since a loader's source cache and
 * its missing-plugin retry belong to one session.
 */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class QueueChapterSpecs(
    private val context: Context,
    private val novels: NovelRepository,
    private val chapters: NovelChapterRepository,
    private val sources: NovelSourceManager,
    private val installer: LnPluginInstaller,
    private val novelPreferences: NovelPreferences,
    private val textCache: NovelChapterTextCache,
    private val downloads: () -> NovelDownloadManager,
    private val service: ChapterTranslationService,
) : ChapterSpecs {

    override fun settingsNow(): String = service.settingsNow()

    override suspend fun specFor(task: TranslationTask): ChapterJobSpec? {
        val chapter = chapters.getById(task.chapterId) ?: return null
        val loader = NovelChapterTextLoader(
            context = context,
            novelRepo = novels,
            sourceManager = sources,
            installer = installer,
            preferences = novelPreferences,
            textCache = textCache,
            readDownloaded = { novel, row -> downloads().getChapterText(novel, row) },
        )
        // The stages before translation do not depend on the renderer, so the novel's own mode is not read
        val prepared = loader.prepared(chapter, own = null).content
        return (service.plan(chapter, prepared) as? ChapterTranslationService.Planned.Job)?.spec
    }
}
