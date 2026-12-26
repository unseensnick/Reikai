package reikai.domain.merge

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.model.Download
import kotlinx.coroutines.flow.first
import reikai.domain.library.StoredType
import reikai.domain.library.contentType
import reikai.domain.manga.MangaMergeManager
import reikai.domain.manga.isOnDevice
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.isOnDevice
import reikai.novel.download.NovelDownloadCache
import reikai.novel.download.NovelDownloadManager
import reikai.novel.download.toDownloadState

/**
 * Which newly arrived chapters an automatic download fetches, for every place that queues them. Whether an
 * entry's chapters are eligible stays that entry's own setting; this only keeps a merge group from fetching one
 * merged chapter twice, whether its sources published it together or one had it on the device already.
 */
@Inject
class NewChapterDownloads(
    private val reconcile: ReconcileMergedChapters,
    private val mangaMergeManager: MangaMergeManager,
    private val novelMergeManager: NovelMergeManager,
    private val units: MergedChapterUnitRepository,
    private val mangaDownloads: DownloadManager,
    private val novelDownloadCache: () -> NovelDownloadCache,
    private val novelDownloads: () -> NovelDownloadManager,
) {

    suspend fun <T> among(type: StoredType, chapters: List<T>, entryOf: (T) -> Long, id: (T) -> Long): List<T> {
        if (chapters.isEmpty()) return chapters
        val memberships = when (type) {
            StoredType.MANGA -> mangaMergeManager.memberships()
            StoredType.NOVELS -> novelMergeManager.memberships()
        }
        return chapters.groupBy { memberships[entryOf(it)] }.flatMap { (groupId, own) ->
            if (groupId == null) return@flatMap own
            val stitch = reconcile.currentStitch(type.contentType, groupId)
            val once = own.onePerMergedChapter(groupId, stitch, entryOf, id)
            val copies = units.getCopiesAsFlow(type.contentType, once.map(id)).first()
            once.filterNot { chapter ->
                copies[id(chapter)].orEmpty().any { it.copy.chapterId != id(chapter) && isHeld(type, it) }
            }
        }
    }

    /** On the device or on its way there. A failed download is neither, so another source may still supply it. */
    private fun isHeld(type: StoredType, copy: ChapterCopyRow): Boolean = with(copy) {
        val id = this.copy.chapterId
        val (queued, onDevice) = when (type) {
            StoredType.MANGA -> mangaDownloads.getQueuedDownloadOrNull(id)?.status to
                mangaDownloads.isOnDevice(chapterName, scanlator, chapterUrl, ownerTitle, ownerSource.toLong())
            StoredType.NOVELS ->
                novelDownloads().queueState.value.find { it.chapterId == id }?.state?.toDownloadState() to
                    novelDownloadCache().isOnDevice(ownerSource, ownerTitle, chapterName, chapterUrl)
        }
        onDevice || (queued != null && queued != Download.State.ERROR)
    }
}
