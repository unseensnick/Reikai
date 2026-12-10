package reikai.translate.page

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.model.Download
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import reikai.domain.entry.EntryId
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationSwitch
import reikai.translate.TranslationPlanning
import reikai.translate.TranslationQueue

/**
 * Pre-translation on download for manga: a chapter downloaded for a manga set to translate joins the background
 * queue, so its pages open translated. Twin of PretranslateDownloads, pinned by TranslationSwitch. Watches the
 * download manager's status rather than joining its lane, so a translation never slows or fails a download.
 */
@Inject
@SingleIn(AppScope::class)
class PretranslateMangaDownloads(
    private val preferences: TranslationPreferences,
    private val downloadManager: DownloadManager,
    private val queue: TranslationQueue,
    private val planning: TranslationPlanning,
    private val subject: MangaQueueSubject,
) {

    fun watch(scope: CoroutineScope) {
        downloadManager.statusFlow()
            .filter { it.status == Download.State.DOWNLOADED }
            .onEach { download ->
                // An engine that charges per use spends only on a tap, never on a download
                val translates = preferences.enabled().get() && preferences.translateDownloads().get() &&
                    TranslationSwitch.translates(download.manga.viewerFlags, preferences.translateMangaPages().get()) &&
                    planning.global().billing(subject.roles) == null
                if (translates) {
                    val _ = queue.enqueue(
                        EntryId.Manga(download.manga.id),
                        listOf(download.chapter.id to download.chapter.sourceOrder),
                    )
                }
            }
            .launchIn(scope)
    }
}
