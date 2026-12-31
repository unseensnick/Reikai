package reikai.novel.download

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.download.ChapterFileGuard
import reikai.domain.download.downloadOwner
import reikai.domain.download.downloadRelease
import reikai.domain.download.withChapterFiles
import reikai.domain.library.StoredType
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.novel.content.NovelHtmlUtils
import reikai.novel.network.NovelImageRequests
import reikai.novel.source.NovelSource

/**
 * Saves a chapter's HTML as its downloaded copy, which the reader prefers to asking the source. Apart
 * from the download manager because a page fetch saves one too, and building the manager reads the
 * persisted queue from the database.
 */
@Inject
@SingleIn(AppScope::class)
class NovelChapterSaver(
    private val provider: NovelDownloadProvider,
    private val cache: NovelDownloadCache,
    private val imageRequests: NovelImageRequests,
    private val chapterRepo: NovelChapterRepository,
    private val fileGuard: ChapterFileGuard,
) {

    suspend fun save(novel: Novel, chapter: NovelChapter, source: NovelSource, html: String): SaveResult =
        write(novel, chapter, prepare(source, html, chapter.url))

    /**
     * [html] with its images embedded so the saved file reads offline (see [inlineChapterImages]). Apart from
     * [write] because it fetches every image, and the download lanes write one at a time. A plain-text chapter,
     * which the reader shows as written by its name ([NovelHtmlUtils.isPlainTextChapter]), is saved as it came.
     */
    suspend fun prepare(source: NovelSource, html: String, chapterUrl: String): String =
        if (html.isBlank() || NovelHtmlUtils.isPlainTextChapter(chapterUrl)) {
            html
        } else {
            inlineChapterImages(html, source.site, imageRequests.forSource(source.id))
        }

    /** Writes [selfContained], from [prepare], as [chapter]'s downloaded copy. */
    suspend fun write(novel: Novel, chapter: NovelChapter, selfContained: String): SaveResult =
        withChapterFiles(StoredType.NOVELS, fileGuard.titleFolder(novel.title)) {
            val access = fileGuard.inspect(StoredType.NOVELS, novel.downloadOwner(), listOf(chapter.downloadRelease()))
            if (!access.writable(chapter.id)) return@withChapterFiles SaveResult.FAILED
            if (selfContained.isBlank()) return@withChapterFiles SaveResult.FAILED
            val fileName = access.destinations[chapter.id] ?: provider.chapterFileName(chapter)
            // Without the url hash, chapters of one name share a file. The first copy saved keeps it, as manga's
            // downloader keeps the first folder: replacing it would show this text under the other chapter.
            if (provider.findChapterFile(novel, chapter)?.name == fileName && isSharedName(novel, chapter, fileName)) {
                return@withChapterFiles SaveResult.NAME_TAKEN
            }
            if (!provider.writeChapter(novel, chapter, selfContained, fileName)) {
                return@withChapterFiles SaveResult.FAILED
            }
            if (chapter.id in access.destinations) {
                cache.addChapter(novel, fileName)
            } else {
                cache.addChapter(novel, chapter)
            }
            SaveResult.SAVED
        }

    private suspend fun isSharedName(novel: Novel, chapter: NovelChapter, fileName: String): Boolean =
        chapterRepo.getByNovelId(novel.id).any { it.id != chapter.id && provider.chapterFileName(it) == fileName }

    enum class SaveResult {
        SAVED,

        /** Another chapter of the same name already has the file, which stays its. */
        NAME_TAKEN,

        /** Nothing to save, or no storage to save it in. */
        FAILED,
    }
}
