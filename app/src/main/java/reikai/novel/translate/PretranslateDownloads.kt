package reikai.novel.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.novel.NovelRepository
import reikai.domain.translate.TranslationPreferences
import reikai.novel.download.NovelChapterSaved

/**
 * Pre-translation on download: a chapter saved for a novel set to translate joins the background queue, so it opens
 * translated with no engine call. Outside the download's own lane, so a translation never slows or fails a download.
 */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class PretranslateDownloads(
    private val preferences: TranslationPreferences,
    private val novels: NovelRepository,
    private val queue: TranslationQueue,
    private val service: NovelChapterTranslation,
) : NovelChapterSaved {

    override suspend fun saved(novelId: Long, chapterId: Long, sourceOrder: Long) {
        if (!preferences.translateDownloads().get()) return
        val novel = novels.getById(novelId) ?: return
        if (service.translates(novel.viewerFlags)) {
            val _ = queue.enqueue(novelId, listOf(chapterId to sourceOrder))
        }
    }
}
