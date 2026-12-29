package reikai.data.novel

import reikai.domain.chapter.ChapterListing
import reikai.domain.chapter.ChapterRefreshDeferred
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.novel.download.NovelDownloadManager
import reikai.novel.host.ChapterItem
import reikai.novel.host.isPartialListing
import reikai.novel.source.NovelSource
import reikai.util.runCatchingCancellable
import tachiyomi.data.chapter.ChapterSanitizer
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
    val listing = ChapterListing<ChapterItem>({ it.chapterNumber?.takeIf { value -> value > 0.0 } }) {
        with(ChapterSanitizer) { it.name.sanitize(novel.title) }
    }
    var seen = 0L
    var mark = walkedThrough
    var failed = false
    suspend fun collect(page: Long) {
        val key = page.toString()
        val listed = when {
            page == 1L && (firstPage.isNotEmpty() || !shrinking) -> firstPage
            fetched?.first == page -> fetched.second
            else -> runCatchingCancellable { source.parsePage(novel.url, key)?.chapters }.getOrNull()
        }
        if (listed.isNullOrEmpty()) {
            if (shrinking) throw ChapterRefreshDeferred()
            if (page in range) failed = true
            return
        }
        if (listed.isPartialListing) {
            if (shrinking) throw ChapterRefreshDeferred()
            failed = true
        }
        listed.forEach { listing.add(it.path, it.copy(page = key)) }
        seen++
        if (page in range && !failed) mark = maxOf(mark, page)
    }
    collect(1L)
    if (alsoPage != null && alsoPage in 2L..toPage && alsoPage !in range) collect(alsoPage)
    for (page in range) collect(page)
    val chapters = listing.chapters()
    val synced = if (chapters.isEmpty()) {
        beforeWrite()
        NovelChapterSyncResult.UNCHANGED
    } else {
        syncChaptersWithNovelSource(
            chapters,
            novel,
            novelChapterRepository,
            novelRepository,
            libraryPreferences,
            syncRules,
            novelDownloadManager = novelDownloadManager,
            walkFrom = walkedThrough,
            keepUnlisted = failed || !knownCount || seen != toPage,
            beforeWrite = beforeWrite,
        )
    }
    return NovelPageWalk(synced, mark)
}
