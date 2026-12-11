package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import mihon.core.metro.AppCoroutineScope
import reikai.domain.entry.EntryId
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
    @AppCoroutineScope private val scope: CoroutineScope,
) : NovelChapterSaved {

    override suspend fun saved(novelId: Long, chapterId: Long, sourceOrder: Long) {
        // An engine that charges per use spends only on a tap, never on a download
        if (!preferences.translateDownloads().get() || service.billing != null) return
        // The download goes on to its next chapter while this one is looked up and queued
        scope.launch {
            val novel = novels.getById(novelId) ?: return@launch
            if (service.translates(novel.viewerFlags)) {
                val _ = queue.enqueue(EntryId.Novel(novelId), listOf(chapterId to sourceOrder))
            }
        }
    }
}
