package reikai.data.novel

import reikai.domain.chapter.ChapterRefreshDeferred
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.novel.download.NovelDownloadManager
import reikai.novel.host.ChapterItem
import reikai.novel.host.isPartialListing
import reikai.novel.source.NovelSource
import reikai.util.runCatchingCancellable
import tachiyomi.domain.library.service.LibraryPreferences

/** What [walkNovelPages] synced, and the page count the next walk starts from. */
data class NovelPageWalk(val synced: NovelChapterSyncResult, val walkedThrough: Long)

/**
 * Stage the requested pages as one listing so a conflict on the last cannot commit the first.
 * The mark stops below the first missing page, so the next refresh tries it again.
 *
 * @param fetched a page the caller already fetched this refresh, with its chapters, synced from those rather than twice.
 */
suspend fun walkNovelPages(
    novel: Novel,
    source: NovelSource,
    walkedThrough: Long,
    toPage: Long,
    novelChapterRepository: NovelChapterRepository,
    novelRepository: NovelRepository,
    libraryPreferences: LibraryPreferences,
    syncRules: NovelChapterSyncRules,
    novelDownloadManager: NovelDownloadManager,
    alsoPage: Long? = null,
    firstPage: List<ChapterItem> = emptyList(),
    fetched: Pair<Long, List<ChapterItem>>? = null,
    shrinking: Boolean = false,
    knownCount: Boolean = true,
    beforeWrite: suspend () -> Unit = {},
): NovelPageWalk {
    val range = (if (shrinking) 2L else maxOf(2L, walkedThrough))..toPage
    val pages = sortedMapOf<Long, List<ChapterItem>>()
    var mark = walkedThrough
    var failed = false
    suspend fun collect(page: Long, required: Boolean = shrinking) {
        val key = page.toString()
        val listed = when {
            page == 1L && (firstPage.isNotEmpty() || !shrinking) -> firstPage
            fetched?.first == page -> fetched.second
            else -> runCatchingCancellable { source.parsePage(novel.url, key)?.chapters }.getOrNull()
        }
        if (listed.isNullOrEmpty()) {
            if (required) throw ChapterRefreshDeferred()
            if (page in range || page == 1L) failed = true
            return
        }
        if (listed.isPartialListing) {
            if (required) throw ChapterRefreshDeferred()
            failed = true
        }
        pages[page] = listed.map { it.copy(page = key) }
        if (page in range && !failed) mark = maxOf(mark, page)
    }
    collect(1L)
    if (alsoPage != null && alsoPage in 2L..toPage && alsoPage !in range) collect(alsoPage)
    for (page in range) collect(page)
    if (pages.isEmpty()) {
        beforeWrite()
        return NovelPageWalk(NovelChapterSyncResult.UNCHANGED, mark)
    }

    suspend fun sync() = syncChaptersWithNovelSource(
        pages.values.flatten(),
        novel,
        novelChapterRepository,
        novelRepository,
        libraryPreferences,
        syncRules,
        novelDownloadManager = novelDownloadManager,
        walkFrom = walkedThrough,
        unknownTotal = !knownCount,
        keepUnlisted = failed || !knownCount || pages.size.toLong() != toPage,
        beforeWrite = beforeWrite,
    )
    val synced = try {
        sync()
    } catch (e: ChapterRefreshDeferred) {
        // Only a pre-write request for more evidence warrants another walk. Never retry a failed
        // commit or use an incomplete network result to claim any chapter is missing.
        // With an unknown total the skipped pages can still account for every old URL.
        // sync keeps unlisted rows protected unless the source actually confirmed its end.
        if (!e.needsFullListing || failed || pages.size.toLong() >= toPage) throw e
        for (page in 1L..toPage) if (page !in pages) collect(page, required = true)
        sync()
    }
    return NovelPageWalk(synced, mark)
}
