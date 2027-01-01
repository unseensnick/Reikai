package reikai.data.novel

import eu.kanade.tachiyomi.data.cache.CoverCache
import kotlinx.datetime.LocalDate
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.ChapterNumberOverrideRepository
import reikai.domain.chapter.ChapterRefreshDeferred
import reikai.domain.chapter.LocalChapterTombstones
import reikai.domain.local.lockedAtCurrentAddress
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelUpdate
import reikai.domain.novel.model.hasCustomCover
import reikai.domain.source.keptCover
import reikai.domain.source.keptDescription
import reikai.domain.source.keptDetail
import reikai.domain.source.keptGenres
import reikai.domain.source.keptStatus
import reikai.domain.source.refreshedCover
import reikai.domain.source.refreshedTitle
import reikai.novel.download.NovelDownloadManager
import reikai.novel.host.ChapterItem
import reikai.novel.host.SourceNovel
import reikai.novel.host.isPartialListing
import reikai.novel.local.LocalNovelSource
import reikai.novel.source.LockedSeriesSource
import reikai.novel.source.NovelSource
import reikai.novel.source.saysNotFound
import reikai.util.runCatchingCancellable
import tachiyomi.domain.chapter.model.NoChaptersException
import tachiyomi.domain.library.service.LibraryPreferences
import kotlin.time.Clock
import kotlin.time.Instant

/** What a refresh makes of the details already stored for a novel. */
enum class StoredDetails {
    /** The novel's own: a field the parse leaves out keeps its stored value, and the title follows [refreshedTitle]. */
    KEPT,

    /**
     * Perhaps another novel's, as the repair finds them: it cannot tell a victim from the neighbour it copied. A parse
     * naming the novel by another title proves them another's, so every source-owned field, title included, takes the
     * parse's and one it leaves out is cleared. Any other parse keeps them, as [KEPT] does.
     */
    SUSPECT,
}

/**
 * Overlay freshly [parsed] source metadata onto the stored [existing] novel. User edits live in the
 * non-destructive `custom_novel_info` overlay, applied on read, so every source-owned field takes the
 * source value; one the parse leaves out falls back to [kept]'s, which is [existing] unless its details
 * are another novel's. Identity and library state stay [existing]'s.
 */
private fun mergeRefreshedNovel(existing: Novel, parsed: Novel, updateTitles: Boolean, kept: Novel): Novel =
    existing.copy(
        // A title cannot be cleared.
        title = refreshedTitle(parsed.sentTitle, existing.favorite, updateTitles) ?: existing.title,
        author = keptDetail(kept.author, parsed.author),
        artist = keptDetail(kept.artist, parsed.artist),
        description = keptDescription(kept.description, parsed.description, parsed.details),
        genre = keptGenres(kept.genre, parsed.genre),
        status = keptStatus(kept.status, parsed.status),
        thumbnailUrl = keptCover(kept.thumbnailUrl, parsed.thumbnailUrl),
        // A partial parse reporting 0 never shrinks a known page count.
        totalPages = parsed.totalPages.takeIf { it > 0L } ?: kept.totalPages,
        initialized = true,
        details = parsed.details.over(kept.details),
    )

private val Novel.sentTitle: String?
    get() = sentNovelName(title)

/** Whether a [StoredDetails.SUSPECT] novel's [parsed] details prove its stored ones another novel's. */
private fun wearsAnothersDetails(existing: Novel, parsed: Novel): Boolean {
    val sent = parsed.sentTitle ?: return false
    return !sent.trim().equals(existing.title.trim(), ignoreCase = true)
}

internal fun Novel.withDetails(parsed: Novel, preferences: LibraryPreferences, details: StoredDetails): Novel {
    val replaced = details == StoredDetails.SUSPECT && wearsAnothersDetails(this, parsed)
    val updateTitles = replaced || preferences.updateMangaTitles.get()
    return mergeRefreshedNovel(this, parsed, updateTitles, kept = if (replaced) Novel.create() else this)
}

/**
 * Stores [parsed] over [existing] and returns the novel as merged: the one write every novel refresh
 * makes. Only the source-owned fields are written, as `UpdateMangaFromRemote` writes a partial
 * `MangaUpdate`, so a library change made after [existing] was read survives. A new title moves the
 * download folder with it, as manga's `renameManga` does. The cover follows manga's rule, [refreshedCover].
 */
suspend fun storeRefreshedNovel(
    existing: Novel,
    parsed: Novel,
    novelRepository: NovelRepository,
    libraryPreferences: LibraryPreferences,
    novelDownloadManager: NovelDownloadManager,
    coverCache: CoverCache,
    manualFetch: Boolean = false,
    details: StoredDetails = StoredDetails.KEPT,
): Novel {
    val merged = existing.withDetails(parsed, libraryPreferences, details)
    val refreshedUrl = keptCover(null, parsed.thumbnailUrl)
    val cover =
        refreshedCover(existing.thumbnailUrl, refreshedUrl, manualFetch, LocalNovelSource.isLocal(existing.source)) {
            existing.hasCustomCover(coverCache)
        }
    if (cover.deletesCachedFile) coverCache.getCoverFile(existing.thumbnailUrl)?.delete()
    val coverLastModified = Clock.System.now().takeIf { cover.stamps }
    if (merged == existing && coverLastModified == null) return existing
    val newTitle = merged.title.takeIf { it != existing.title }
    suspend fun write(titleToStore: String?) = novelRepository.update(
        NovelUpdate(existing.id) {
            title = titleToStore
            author = merged.author
            artist = merged.artist
            description = merged.description
            genre = merged.genre
            status = merged.status
            thumbnailUrl = merged.thumbnailUrl
            this.coverLastModified = coverLastModified
            totalPages = merged.totalPages
            this.details = merged.details
            initialized = true
        },
    )
    // Protected downloads keep the old title. The other refreshed details can still be stored.
    val stored = if (newTitle == null) {
        val _ = write(null)
        merged
    } else if (novelDownloadManager.renameNovel(existing, newTitle) { write(newTitle) } == null) {
        val _ = write(null)
        merged.copy(title = existing.title)
    } else {
        merged
    }
    return coverLastModified?.let { stored.copy(coverLastModified = it) } ?: stored
}

/**
 * [block] under this source's hold on [novel]'s series when it has one to give, at the address the series has once
 * the hold is taken (an organize or relink it waited behind may have moved it), else at once. Only the address is
 * read again: a caller may pass a novel it changed on purpose, such as [withoutPageCount].
 */
internal suspend fun <T> NovelSource.seriesLocked(
    novel: Novel,
    novelRepository: NovelRepository,
    block: suspend (Novel) -> T,
): T = if (this is LockedSeriesSource) {
    lockedAtCurrentAddress(
        novel,
        Novel::url,
        { held ->
            novelRepository.getById(held.id)?.url?.takeIf { it != held.url }?.let { held.copy(url = it) } ?: held
        },
        { url, run -> locked(url, run) },
        block,
    )
} else {
    block(novel)
}

/**
 * [this] for a write that syncs no chapters. The stored page count is the mark the next update walks from, so raising
 * it without walking would leave the pages between never fetched. Zero keeps the stored count.
 */
fun Novel.withoutPageCount(): Novel = copy(totalPages = 0L)

/** What [refreshNovelFromSource] left stored: the merged novel, and the chapters its syncs report as new. */
data class NovelRefreshResult(val novel: Novel, val newChapters: List<NovelChapter>)

/**
 * Check the requested pages together before changing the chapter list or advancing the page count.
 * An incomplete replacement raises [ChapterRefreshDeferred]. An empty unpaged response still
 * saves details and raises [NoChaptersException].
 */
suspend fun refreshNovelFromSource(
    novel: Novel,
    source: NovelSource,
    novelChapterRepository: NovelChapterRepository,
    novelRepository: NovelRepository,
    libraryPreferences: LibraryPreferences,
    syncRules: NovelChapterSyncRules,
    coverCache: CoverCache,
    // Required: without it a re-titled chapter or novel leaves its download behind under the old name
    novelDownloadManager: NovelDownloadManager,
    manualFetch: Boolean = false,
    fetchWindow: ClosedRange<LocalDate>? = null,
    details: StoredDetails = StoredDetails.KEPT,
    viewedPage: Long? = null,
    updateDetails: Boolean = true,
): NovelRefreshResult = source.seriesLocked(novel, novelRepository) { current ->
    // The parse and every row write under one hold of a local series' lock, so a move of its files cannot
    // land between them; any other source runs this at once.
    val sourceNovel = source.parseNovel(current.url)
    val parsed = sourceNovel.toNovel(sourceId = source.id, favorite = current.favorite)
    // A parse reporting 0 pages sent no count, and the stored one is only how far walks got: neither drops a page.
    val sentPages = parsed.totalPages.takeIf { it > 0L }
    // A disproved count holds only while the source keeps sending it, or a later real shrink to it keeps its rows.
    // A count below a stored chapter's page needs checking.
    val rowsPastLast = sentPages != null &&
        novelChapterRepository.getDistinctPages(current.id).any { (it.toLongOrNull() ?: 0L) > sentPages }
    // A plugin whose count parse falls back too low still lists the page after it, so that count drops nothing.
    // A count a probe once disproved is stored and trusted while the source keeps sending it, so the probe runs once.
    val knownLow = rowsPastLast && novelRepository.getDisprovedPageCount(current.id) == sentPages
    val probePage = sentPages?.takeIf { rowsPastLast && !knownLow }?.plus(1)
    val probed = probePage?.let { page -> source.listedChapters(current.url, page)?.let { page to it } }
    val disproved = knownLow || probed != null
    val dropsPages = rowsPastLast && !disproved
    // A failed walk can leave the high-water mark below a page it already stored.
    val sourcePages = when {
        disproved -> maxOf(current.totalPages, checkNotNull(sentPages) + 1L)
        sentPages != null -> sentPages
        else -> current.totalPages
    }
    if (dropsPages) {
        if (sourceNovel.chapters?.isPartialListing == true) throw ChapterRefreshDeferred()
        if (sourcePages == 1L && sourceNovel.chapters.isNullOrEmpty()) throw ChapterRefreshDeferred()
    }

    val target = if (updateDetails) current.withDetails(parsed, libraryPreferences, details) else current
    var merged = current
    suspend fun storeDetails() {
        if (updateDetails) {
            merged = storeRefreshedNovel(
                current,
                parsed.withoutPageCount(),
                novelRepository,
                libraryPreferences,
                novelDownloadManager,
                coverCache,
                manualFetch,
                details,
            )
        }
    }
    val pageCount: Long
    val synced = if (sourcePages > 1L) {
        val walk = walkNovelPages(
            target,
            source,
            walkedThrough = minOf(sourcePages, current.totalPages),
            toPage = sourcePages,
            novelChapterRepository,
            novelRepository,
            libraryPreferences,
            syncRules,
            novelDownloadManager = novelDownloadManager,
            alsoPage = viewedPage,
            firstPage = sourceNovel.chapters.orEmpty(),
            shrinking = dropsPages,
            knownCount = sentPages != null && !disproved,
            fetched = probed,
            beforeWrite = ::storeDetails,
        )
        pageCount = walk.walkedThrough
        walk.synced
    } else {
        pageCount = sourcePages
        syncFirstPage(
            sourceNovel,
            target,
            novelChapterRepository,
            novelRepository,
            libraryPreferences,
            syncRules,
            novelDownloadManager,
            pages = 1L,
            beforeWrite = ::storeDetails,
            confirmedSinglePage = sentPages == 1L,
        )
    }
    sentPages?.let { novelRepository.clearDisprovedPageCountUnless(current.id, it) }
    probed?.let { (page, _) -> novelRepository.setDisprovedPageCount(current.id, page - 1) }
    if (synced == null) throw NoChaptersException()
    if (pageCount != merged.totalPages) {
        val _ = novelRepository.update(NovelUpdate(merged.id) { totalPages = pageCount })
        merged = merged.copy(totalPages = pageCount)
    }
    predictNovelFetchInterval(
        merged,
        synced.changed,
        synced.foundRelease,
        manualFetch,
        novelChapterRepository,
        novelRepository,
        fetchWindow,
    )
    NovelRefreshResult(merged, synced.newChapters)
}

/**
 * Stores a novel the user opened but has not added: a non-favourite row with its first page of chapters,
 * so it can be viewed without being silently added. [NovelRepository.insertOrGet] reuses a row created
 * meanwhile instead of duplicating it. Null when the row could not be written.
 */
suspend fun insertOpenedNovel(
    sourceNovel: SourceNovel,
    sourceId: String,
    novelRepository: NovelRepository,
    novelChapterRepository: NovelChapterRepository,
    libraryPreferences: LibraryPreferences,
    syncRules: NovelChapterSyncRules,
    novelDownloadManager: NovelDownloadManager,
): Novel? {
    val target = novelRepository.insertOrGet(sourceNovel.toNovel(sourceId = sourceId, favorite = false))
        ?: return null
    syncOpenedChapters(
        sourceNovel,
        target,
        novelRepository,
        novelChapterRepository,
        libraryPreferences,
        syncRules,
        novelDownloadManager,
    )
    return target
}

/**
 * Syncs the first page of an opened novel's chapters and predicts its next update. Only the first page:
 * the details screen fetches the others as they are shown, where [refreshNovelFromSource] walks them all.
 */
suspend fun syncOpenedChapters(
    sourceNovel: SourceNovel,
    target: Novel,
    novelRepository: NovelRepository,
    novelChapterRepository: NovelChapterRepository,
    libraryPreferences: LibraryPreferences,
    syncRules: NovelChapterSyncRules,
    novelDownloadManager: NovelDownloadManager,
    beforeWrite: suspend () -> Unit = {},
) {
    val synced = syncFirstPage(
        sourceNovel,
        target,
        novelChapterRepository,
        novelRepository,
        libraryPreferences,
        syncRules,
        novelDownloadManager,
        beforeWrite = beforeWrite,
        pages = sourceNovel.totalPages.toLong().takeIf { it > 0L } ?: target.totalPages,
    ) ?: return
    predictNovelFetchInterval(
        target,
        synced.changed,
        synced.foundRelease,
        manualFetch = false,
        novelChapterRepository,
        novelRepository,
    )
}

/**
 * Only a successful empty response, a source without pages, or a site that says the page does not exist can
 * corroborate a shorter listing. Chapters it no longer lists are kept as unavailable, never deleted.
 */
private suspend fun NovelSource.listedChapters(novelPath: String, page: Long): List<ChapterItem>? {
    val answer = runCatchingCancellable { parsePage(novelPath, page.toString()) }
        .getOrElse { if (it.saysNotFound()) return null else throw ChapterRefreshDeferred() }
        ?: return null
    val listed = answer.chapters ?: throw ChapterRefreshDeferred()
    if (listed.isPartialListing) throw ChapterRefreshDeferred()
    return listed.takeIf { it.isNotEmpty() }
}

/**
 * Syncs the chapters [sourceNovel] parsed with [novel], or returns null when it parsed none. [pages] is the count the
 * caller trusts, never a raw 0 from the parse: an unpaged sync requires a complete listing.
 */
private suspend fun syncFirstPage(
    sourceNovel: SourceNovel,
    novel: Novel,
    novelChapterRepository: NovelChapterRepository,
    novelRepository: NovelRepository,
    libraryPreferences: LibraryPreferences,
    syncRules: NovelChapterSyncRules,
    novelDownloadManager: NovelDownloadManager,
    pages: Long,
    beforeWrite: suspend () -> Unit,
    confirmedSinglePage: Boolean = false,
): NovelChapterSyncResult? {
    val chapters = sourceNovel.chapters?.takeIf { it.isNotEmpty() } ?: run {
        beforeWrite()
        return null
    }
    // A paged source's first page is page "1"; tag it so the page-"1" query finds these rows.
    val paged = pages > 1L || (
        !confirmedSinglePage &&
            novelChapterRepository.getDistinctPages(novel.id).any { (it.toLongOrNull() ?: 0L) > 1L }
        )
    val pageTag = if (paged) "1" else null
    return syncChaptersWithNovelSource(
        chapters,
        novel,
        novelChapterRepository,
        novelRepository,
        libraryPreferences,
        syncRules,
        page = pageTag,
        beforeWrite = beforeWrite,
        novelDownloadManager = novelDownloadManager,
    )
}
