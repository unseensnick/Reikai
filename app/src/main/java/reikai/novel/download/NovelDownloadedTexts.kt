package reikai.novel.download

import dev.zacsweers.metro.Inject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import logcat.LogPriority
import org.jsoup.Jsoup
import reikai.domain.merge.MergeScope
import reikai.domain.merge.hiddenAsShown
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.downloadedChapterIds
import reikai.domain.novel.interactor.GetNextNovelChapter
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.ownersOf
import reikai.domain.source.isInstalled
import reikai.novel.content.NovelHtmlUtils
import reikai.novel.local.LocalNovelSource
import reikai.novel.source.NovelSourceManager
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.system.logcat

/**
 * [onDisk] is what a pass reads, [total] every chapter in the scope, for the share it covers, and [missing]
 * the copies a download of the rest fetches: an installed source's where the shown one's is gone, none where no
 * installed source has the chapter.
 */
data class NovelDownloadedChapters(
    val onDisk: List<NovelChapter>,
    val total: Int,
    val missing: List<NovelChapter>,
)

/**
 * The downloaded chapters a novel-wide pass over text reads, in the reader's scope and order, and their
 * visible text. Search and word count both read through here, before the reader's find-and-replace rules.
 */
@Inject
class NovelDownloadedTexts(
    private val getNextNovelChapter: GetNextNovelChapter,
    private val novelRepository: NovelRepository,
    private val downloadCache: NovelDownloadCache,
    private val downloadManager: () -> NovelDownloadManager,
    private val localNovels: LocalNovelSource,
    private val sourceManager: NovelSourceManager,
) {
    suspend fun chaptersOf(novelId: Long, sourceScoped: Boolean): NovelDownloadedChapters {
        // Which sources are installed decides only the copies [NovelDownloadedChapters.missing] downloads.
        val reading = getNextNovelChapter.readingRows(
            novelId,
            sourceScoped,
            isInstalled = { sourceManager.isInstalled(it.source) },
        ) { chapters, owners -> downloadCache.downloadedChapterIds(chapters, owners) }
        val isHidden = MergeScope.of(sourceScoped).hiddenAsShown(
            reading.pooled,
            reading.stitch,
            { it.id },
            getNextNovelChapter.hiddenAmong(reading.rows + reading.pooled),
        )
        val shown = reading.rows.filterNot(isHidden).sortedWith(getNextNovelChapter.readingOrder(novelId))
        val onDisk = downloadCache.downloadedChapterIds(shown, novelRepository.ownersOf(shown))
        val notOnDisk = shown.filterNot { it.id in onDisk }
        return NovelDownloadedChapters(
            shown.filter {
                it.id in onDisk
            },
            shown.size,
            reading.downloadTargets.of(notOnDisk, reading.pooled + notOnDisk) { it.id },
        )
    }

    /**
     * [chapter]'s HTML as stored on the device, or null when [owners] (from `ownersOf`) lacks its novel or
     * no download file holds it. Throws for a file that cannot be read.
     */
    suspend fun storedHtml(chapter: NovelChapter, owners: Map<Long, Novel>): String? =
        storedText(chapter, owners)?.let { htmlOf(it, chapter) }

    /** [raw], a chapter's stored text, as [storedHtml] gives it. */
    fun htmlOf(raw: String, chapter: NovelChapter): String = NovelHtmlUtils.normalizeContentForHtml(raw, chapter.url)

    /** [chapter]'s text as it is on the device, before any stage runs; null when it is not there. */
    suspend fun storedText(chapter: NovelChapter, owners: Map<Long, Novel>): String? {
        val owner = owners[chapter.novelId] ?: return null
        // A local chapter's text is its book, which counts as on disk with no download file.
        return if (LocalNovelSource.isLocal(owner.source)) {
            localNovels.parseChapter(chapter.url)
        } else {
            downloadManager().getChapterText(owner, chapter)
        }
    }

    /** Hands [onChapter] each of [chapters] with its visible text, or null for a file that cannot be read. */
    suspend fun readEach(chapters: List<NovelChapter>, onChapter: suspend (NovelChapter, String?) -> Unit) {
        val owners = novelRepository.ownersOf(chapters)
        for (chapter in chapters) {
            currentCoroutineContext().ensureActive()
            val text = runCatchingCancellable {
                storedHtml(chapter, owners)?.let { Jsoup.parse(it).body().text() }
            }
                .onFailure { logcat(LogPriority.WARN, it) { "Could not read the downloaded text of ${chapter.name}" } }
                .getOrNull()
            onChapter(chapter, text)
        }
    }
}
