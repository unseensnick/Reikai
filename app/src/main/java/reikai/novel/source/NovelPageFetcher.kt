package reikai.novel.source

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.cache.CoverCache
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import logcat.LogPriority
import reikai.data.novel.NovelChapterSyncRules
import reikai.data.novel.predictNovelFetchInterval
import reikai.data.novel.storeRefreshedNovel
import reikai.data.novel.syncChaptersWithNovelSource
import reikai.data.novel.toNovel
import reikai.data.novel.withoutPageCount
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.ChapterNumberOverrideRepository
import reikai.domain.chapter.LocalChapterTombstones
import reikai.domain.download.ChapterSaved
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.merge.NewChapterDownloads
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.interactor.FilterNovelChaptersForDownload
import reikai.novel.download.NovelChapterSaver
import reikai.novel.download.NovelChapterSaver.SaveResult
import reikai.novel.download.NovelDownloadManager
import reikai.util.changedKeys
import reikai.util.logFailure
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.library.service.LibraryPreferences

/**
 * Applies a page the user loaded in the in-app browser to a stored novel, through its source's
 * [NovelPageFetch]: details and chapters as a refresh stores them, a chapter's text as a download does.
 */
@Inject
@SingleIn(AppScope::class)
class NovelPageFetcher(
    private val novelRepo: NovelRepository,
    private val chapterRepo: NovelChapterRepository,
    private val sourceManager: NovelSourceManager,
    private val libraryPreferences: LibraryPreferences,
    private val syncRules: NovelChapterSyncRules,
    private val coverCache: CoverCache,
    private val saver: NovelChapterSaver,
    private val novelDownloadManager: () -> NovelDownloadManager,
    private val filterChaptersForDownload: FilterNovelChaptersForDownload,
    private val newChapterDownloads: NewChapterDownloads,
    private val savedAsDownload: ChapterSaved,
) {

    // Each chapter whose text a page replaced since the process began, to how many times it was
    private val saves = MutableStateFlow(emptyMap<Long, Int>())

    /** The chapters whose text a page just replaced, so a reader showing one reloads it, whenever the save lands. */
    val chapterSaved: Flow<Long> = saves.changedKeys()

    /** What a page can be used for on [novelId]'s source; empty when it takes no page. */
    suspend fun kinds(novelId: Long): Set<NovelPageKind> =
        novelRepo.getById(novelId)?.let { sourceManager.get(it.source) }?.pageFetch?.kinds.orEmpty()

    suspend fun useForDetails(novelId: Long, url: String, html: String): Boolean = attempt {
        val novel = novelRepo.getById(novelId) ?: return@attempt false
        val source = sourceManager.get(novel.source) ?: return@attempt false
        val fetch = source.pageFetch ?: return@attempt false
        val parsed = fetch.details(novel.url, url, html).toNovel(sourceId = source.id, favorite = novel.favorite)
        // A novel with no chapters yet has nothing to walk from, and its page selector needs the count.
        val details = if (chapterRepo.getByNovelId(novel.id).isEmpty()) parsed else parsed.withoutPageCount()
        val _ = storeRefreshedNovel(novel, details, novelRepo, libraryPreferences, novelDownloadManager(), coverCache)
        true
    } ?: false

    /** How many chapters the page listed, 0 when it listed none, or null when it could not be read. */
    suspend fun useForChapters(novelId: Long, url: String, html: String): Int? = attempt {
        val novel = novelRepo.getById(novelId) ?: return@attempt null
        val fetch = sourceManager.get(novel.source)?.pageFetch ?: return@attempt null
        val chapters = fetch.chapters(novel.url, url, html)
        if (chapters.isEmpty()) return@attempt 0
        // As a refresh does, a re-titled chapter's download follows it and the next check is worked out again. Unlike
        // one, it removes nothing: a site may spread its list over several pages, and this is one of them.
        val synced = syncChaptersWithNovelSource(
            chapters,
            novel,
            chapterRepo,
            novelRepo,
            libraryPreferences,
            syncRules,
            novelDownloadManager = novelDownloadManager(),
            keepUnlisted = true,
        )
        predictNovelFetchInterval(
            novel,
            synced.changed,
            synced.foundRelease,
            manualFetch = true,
            chapterRepo,
            novelRepo,
        )
        // As a refresh does, so the download-new-chapters setting covers chapters a page brought in too.
        val eligible = filterChaptersForDownload.await(novel, synced.newChapters)
        val toDownload = newChapterDownloads.among(StoredType.NOVELS, eligible, { it.novelId }, { it.id })
        if (toDownload.isNotEmpty()) novelDownloadManager().downloadChapters(toDownload)
        chapters.size
    }

    suspend fun useForChapterText(chapterId: Long, url: String, html: String): ChapterFromPage = attempt {
        val chapter = chapterRepo.getById(chapterId) ?: return@attempt ChapterFromPage.UNREADABLE
        val novel = novelRepo.getById(chapter.novelId) ?: return@attempt ChapterFromPage.UNREADABLE
        val source = sourceManager.get(novel.source) ?: return@attempt ChapterFromPage.UNREADABLE
        val fetch = source.pageFetch ?: return@attempt ChapterFromPage.UNREADABLE
        val text = fetch.chapterText(chapter.url, url, html)
        if (text.isBlank()) return@attempt ChapterFromPage.NO_TEXT
        when (saver.save(novel, chapter, source, text)) {
            SaveResult.SAVED -> ChapterFromPage.SAVED.also {
                saves.update { it + (chapterId to (it[chapterId] ?: 0) + 1) }
                // Never fails the save it follows, as with a download
                runCatchingCancellable {
                    savedAsDownload.saved(EntryId.Novel(novel.id), chapterId, chapter.sourceOrder)
                }
                    .onFailure { logcat(LogPriority.WARN, it) { "Queueing a saved page's translation failed" } }
            }
            SaveResult.NAME_TAKEN -> ChapterFromPage.NAME_TAKEN
            SaveResult.FAILED -> ChapterFromPage.UNREADABLE
        }
    } ?: ChapterFromPage.UNREADABLE

    enum class ChapterFromPage { SAVED, NO_TEXT, NAME_TAKEN, UNREADABLE }

    // A source's parser runs on a page it did not request, so a failure is reported, never thrown.
    private suspend fun <T> attempt(block: suspend () -> T): T? = runCatchingCancellable { withIOContext { block() } }
        .onFailure { logFailure(it) { "Could not use the page" } }
        .getOrNull()
}
