package reikai.novel.download

import dev.zacsweers.metro.Inject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import logcat.LogPriority
import org.jsoup.Jsoup
import reikai.domain.merge.MergeScope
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
        downloadCache.awaitInitialIndex()
        // Which sources are installed decides only the copies [NovelDownloadedChapters.missing] downloads.
        val reading = getNextNovelChapter.readingRows(
            novelId,
            sourceScoped,
            isInstalled = { sourceManager.isInstalled(it.source) },
        ) { chapters, owners -> downloadCache.downloadedChapterIds(chapters, owners) }
        val isHidden = getNextNovelChapter.hiddenAmong(
            MergeScope.of(sourceScoped),
            reading.rows + reading.pooled,
            reading.stitch,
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

    fun htmlOf(raw: String, chapter: NovelChapter): String = NovelHtmlUtils.normalizeContentForHtml(raw, chapter.url)

    /** Each remote novel shares a guarded read pass. Local text comes straight from the book. */
    internal fun reader(chapters: List<NovelChapter>, owners: Map<Long, Novel>): suspend (NovelChapter) -> String? {
        val readers = chapters.groupBy { it.novelId }.mapValues { (id, rows) ->
            val owner = owners[id]
            if (owner == null ||
                LocalNovelSource.isLocal(owner.source)
            ) {
                null
            } else {
                downloadManager().bookReader(owner, rows)
            }
        }
        return { chapter ->
            val read = readers[chapter.novelId]
            when {
                read != null -> read(chapter)
                chapter.novelId in owners -> localNovels.parseChapter(chapter.url)
                else -> null
            }
        }
    }

    /** Hands [onChapter] each of [chapters] with its visible text, or null for a file that cannot be read. */
    suspend fun readEach(chapters: List<NovelChapter>, onChapter: suspend (NovelChapter, String?) -> Unit) {
        val read = reader(chapters, novelRepository.ownersOf(chapters))
        for (chapter in chapters) {
            currentCoroutineContext().ensureActive()
            val text = runCatchingCancellable {
                read(chapter)?.let { Jsoup.parse(htmlOf(it, chapter)).body().text() }
            }
                .onFailure {
                    logcat(LogPriority.WARN, it) { "Could not read the downloaded text of chapter ${chapter.id}" }
                }
                .getOrNull()
            onChapter(chapter, text)
        }
    }
}
