package reikai.data.novel

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import reikai.domain.chapter.ArrivingChapter
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.ChapterNumberOverrideRepository
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.LocalChapterTombstones
import reikai.domain.chapter.StoredChapter
import reikai.domain.chapter.SyncedChapter
import reikai.domain.chapter.appliedTo
import reikai.domain.chapter.chapterArrivals
import reikai.domain.chapter.foundRelease
import reikai.domain.chapter.groupsExcluded
import reikai.domain.chapter.recognizeChapterNumbers
import reikai.domain.library.StoredType
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelUpdate
import reikai.novel.download.NovelDownloadManager
import reikai.novel.host.ChapterItem
import reikai.novel.local.LocalNovelSource
import tachiyomi.data.chapter.ChapterSanitizer
import tachiyomi.domain.chapter.model.NoChaptersException
import tachiyomi.domain.library.service.LibraryPreferences
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock

/**
 * Novel-side parallel of the manga `syncChaptersWithSource`, in one transaction. A re-added chapter inherits the
 * read/bookmark state and `dateFetch` of the one it replaces. A [page] sync matches against the whole novel, so a
 * chapter that moved pages is re-tagged in place, and drops only the rows past [dropPagesAbove], the source's last
 * page, once every page below it synced: one page cannot tell a removed chapter from one that moved. Null syncs the
 * whole novel and drops what is not listed, or nothing with [keepUnlisted], for a list that may be partial.
 * [pageOpened]: the page opened since the last walk. The caller predicts the next update.
 */
suspend fun syncChaptersWithNovelSource(
    rawSourceChapters: List<ChapterItem>,
    novel: Novel,
    novelChapterRepository: NovelChapterRepository,
    novelRepository: NovelRepository,
    libraryPreferences: LibraryPreferences,
    syncRules: NovelChapterSyncRules,
    page: String? = null,
    pageOpened: Boolean = false,
    novelDownloadManager: NovelDownloadManager,
    dropPagesAbove: Long? = null,
    keepUnlisted: Boolean = false,
): NovelChapterSyncResult =
    // One sync of a novel at a time: each renumbers every stored page from the list it read, so a details page
    // fetch beside an update walk wrote back the order the other had already moved.
    syncLocks.computeIfAbsent(novel.id) { Mutex() }.withLock {
        syncUnlocked(
            rawSourceChapters, novel, novelChapterRepository, novelRepository, libraryPreferences, syncRules,
            page, pageOpened, novelDownloadManager, dropPagesAbove, keepUnlisted,
        )
    }

/**
 * [this], part of a source's list, in its place among all [stored]: a chapter only the part has goes beside its
 * neighbour there, and a part sharing no chapter goes before the first one numbered past its [firstNumber].
 */
private fun List<NovelChapter>.placedAmong(stored: List<NovelChapter>, firstNumber: Double): List<NovelChapter> {
    val order = stored.sortedBy { it.sourceOrder }.toMutableList()
    val placed = stored.mapTo(HashSet()) { it.url }
    val neighbour = firstOrNull { it.url in placed }
    val start = when {
        neighbour != null -> order.indexOfFirst { it.url == neighbour.url }
        else -> order.indexOfFirst { it.chapterNumber > firstNumber }
    }
    var next = if (start < 0) order.size else start
    for (chapter in this) {
        if (placed.add(chapter.url)) {
            order.add(next++, chapter)
        } else {
            next = order.indexOfFirst { it.url == chapter.url } + 1
        }
    }
    val drafts = associateBy { it.url }
    return order.mapIndexed { i, chapter ->
        (drafts[chapter.url]?.copy(page = chapter.page) ?: chapter).copy(sourceOrder = i.toLong())
    }
}

private val syncLocks = ConcurrentHashMap<Long, Mutex>()

private suspend fun syncUnlocked(
    rawSourceChapters: List<ChapterItem>,
    novel: Novel,
    novelChapterRepository: NovelChapterRepository,
    novelRepository: NovelRepository,
    libraryPreferences: LibraryPreferences,
    syncRules: NovelChapterSyncRules,
    page: String?,
    pageOpened: Boolean,
    novelDownloadManager: NovelDownloadManager,
    dropPagesAbove: Long?,
    keepUnlisted: Boolean,
): NovelChapterSyncResult {
    if (rawSourceChapters.isEmpty()) throw NoChaptersException()

    val novelId = novel.id
    require(novelId > 0L) { "syncChaptersWithNovelSource requires a persisted novel (id > 0)" }

    val (numberOverrides, copyMarks, tombstones, hiddenCarry) = syncRules
    val dbChapters = novelChapterRepository.getByNovelId(novelId)

    val drafts = rawSourceChapters.toDrafts(novelId, novel.title, page)
    val draftUrls = drafts.mapTo(HashSet()) { it.url }
    val droppedPages = dropPagesAbove?.let { last ->
        dbChapters.filter { it.url !in draftUrls && (it.page.toLongOrNull() ?: 0L) > last }
    }.orEmpty()
    // A page sync numbers the novel's whole stored list with its page in place, in page then listing
    // order, so a chapter at a page edge reads as one list reads it, whichever page arrived first. Its
    // source order is the place in that list too: a plugin's index restarts on every page, and every
    // reading order (details, reader, stitch) sorts by source order alone.
    val listed = when {
        keepUnlisted -> drafts.placedAmong(dbChapters, numbered(novel.title, drafts).first().chapterNumber)
        page?.toLongOrNull() == null -> drafts
        else ->
            dbChapters.filter { it.url !in draftUrls && it.page != page && it.page.toLongOrNull() != null }
                .minus(droppedPages.toSet())
                .plus(drafts)
                .sortedWith(compareBy({ it.page.toLong() }, { it.sourceOrder }))
                .mapIndexed { i, chapter -> chapter.copy(sourceOrder = i.toLong()) }
    }
    // A number the user corrected replaces the source's, by the rule the manga sync applies too.
    val overrides = numberOverrides.getByOwner(StoredType.NOVELS, novelId)
    val overridden = overrides.appliedTo(
        numbered(novel.title, listed),
        urlOf = { it.url },
        numberOf = { it.chapterNumber },
        withNumber = { chapter, number -> chapter.copy(chapterNumber = number) },
    )
    numberOverrides.updateSourceNumbers(StoredType.NOVELS, novelId, overridden.moved)
    val (sourceChapters, aroundPage) = overridden.chapters.partition { it.url in draftUrls }

    val toAdd = mutableListOf<NovelChapter>()
    val toChange = mutableListOf<NovelChapter>()
    // (old, new) pairs for chapters whose title changed; their downloaded file is renamed post-commit.
    val downloadRenames = mutableListOf<Pair<NovelChapter, NovelChapter>>()

    // A novel stores a url once (51.sqm merged the copies earlier page-scoped syncs left)
    val dbByUrl = dbChapters.associateBy { it.url }
    val sourceUrls = sourceChapters.mapTo(mutableSetOf()) { it.url }
    val sourceNumbers = overridden.chapters.associate { it.url to it.chapterNumber }
    // A local group member's folder or book gone from the local folder could not be read, so its rows stay as they
    // are; a local book's chapter whose file is still there fails the refresh, as a local manga's does.
    val isLocal = LocalNovelSource.isLocal(novel.source)
    val unlisted = if (page == null && !keepUnlisted) dbChapters.filterNot { it.url in sourceUrls } else droppedPages
    val held = tombstones.held(StoredType.NOVELS, isLocal, novel.url, unlisted.map { it.toSyncedChapter() })
    val toDelete = unlisted.filterNot { it.url in held }
    tombstones.confirm(StoredType.NOVELS, isLocal, toDelete.map { it.toSyncedChapter() }, sourceUrls)

    val managedUrls = mutableSetOf<String>()
    for (sourceChapter in sourceChapters) {
        if (sourceChapter.url in managedUrls) continue
        managedUrls += sourceChapter.url

        val dbChapter = dbByUrl[sourceChapter.url]
        if (dbChapter == null) {
            toAdd.add(sourceChapter)
            continue
        }
        // A source that stops dating a chapter or naming its group keeps the stored value, as manga's
        // coalescing update does.
        val updated = dbChapter.copy(
            name = sourceChapter.name,
            dateUpload = sourceChapter.dateUpload ?: dbChapter.dateUpload,
            chapterNumber = sourceChapter.chapterNumber,
            sourceOrder = sourceChapter.sourceOrder,
            page = sourceChapter.page,
            scanlator = sourceChapter.scanlator ?: dbChapter.scanlator,
            scanlators = sourceChapter.scanlators.ifEmpty { dbChapter.scanlators },
            rawChapterNumber = sourceChapter.rawChapterNumber,
        )
        if (updated != dbChapter) {
            toChange.add(updated)
            // A re-titled chapter changes its stable-name download path; queue its file rename below.
            if (dbChapter.name != sourceChapter.name) downloadRenames += dbChapter to updated
        }
    }
    // A chapter on another page that the page in place renumbered or moved.
    aroundPage.forEach { chapter ->
        val dbChapter = dbByUrl.getValue(chapter.url)
        if (chapter.chapterNumber != dbChapter.chapterNumber || chapter.sourceOrder != dbChapter.sourceOrder) {
            toChange.add(dbChapter.copy(chapterNumber = chapter.chapterNumber, sourceOrder = chapter.sourceOrder))
        }
    }

    if (toAdd.isEmpty() && toDelete.isEmpty() && toChange.isEmpty()) return NovelChapterSyncResult.UNCHANGED

    val now = Clock.System.now()
    val markDuplicateAsRead = libraryPreferences.markDuplicateReadChapterAsRead.get()
        .contains(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_NEW)
    // The user's copy marks bend the rule as they do in the reader; read only when the rule runs.
    val marks = if (markDuplicateAsRead) copyMarks.loadedMarks(StoredType.NOVELS, novelId) else emptyMap()
    // A re-listed chapter arrives under the source's number, not the user's correction of it.
    val removedNumbers = toDelete.associate { it.url to (overrides[it.url]?.sourceNumber ?: it.chapterNumber) }
    // Plugins list oldest first and the kernel reads newest first, as manga sources list, so the newest
    // arrival takes the latest fetch date.
    val arrivals = chapterArrivals(
        added = toAdd.asReversed().map {
            ArrivingChapter(it.chapterNumber, it.read, it.bookmark, it.dateUpload, it.name, it.scanlator, marks[it.url])
        },
        stored = dbChapters.map { it.toStoredChapter(sourceNumbers[it.url] ?: it.chapterNumber, marks[it.url]) },
        removed = toDelete.map { it.toStoredChapter(removedNumbers.getValue(it.url)) },
        markDuplicateAsRead = markDuplicateAsRead,
        now = now,
    ).asReversed()
    val changedOrDuplicateReadUrls = toAdd.zip(arrivals)
        .filter { (_, arrival) -> arrival.isChangedOrDuplicate }
        .mapTo(mutableSetOf()) { (chapter, _) -> chapter.url }
    val updatedToAdd = toAdd.zip(arrivals) { chapter, arrival ->
        chapter.copy(
            dateFetch = arrival.dateFetch,
            dateUpload = arrival.dateUpload,
            read = arrival.read,
            bookmark = arrival.bookmark,
        )
    }

    // A re-listed chapter keeps the fetch date, so it keeps the hidden mark too, before the list can show it.
    hiddenCarry.await(
        StoredType.NOVELS,
        novel.source,
        removedNumbers,
        novel.source,
        toAdd.associate { it.url to it.chapterNumber },
    )

    // A local book keeps a removed chapter's reading state and gives it back when the chapter returns, in
    // the write's own transaction; a chapter that came back is not new.
    val revived = tombstones.around(
        StoredType.NOVELS,
        novelId,
        isLocal,
        removed = toDelete.map { it.toSyncedChapter() },
        arriving = updatedToAdd.map { it.toSyncedChapter() },
    ) {
        novelChapterRepository.updateFromRemote(toDelete.map { it.id }, updatedToAdd, toChange)
    }
    val insertedChapters = revived.result
    changedOrDuplicateReadUrls += revived.urls

    // novels.last_update tracks the last time the chapter list changed at all; only on a real change.
    val _ = novelRepository.update(NovelUpdate(novel.id) { lastUpdate = now })

    // Relocate any downloaded file whose chapter was re-titled, so recognition follows the new name
    // (mirrors the manga rename-on-sync, pinned by RenameOnSyncConformanceTest). No-op when the chapter
    // isn't downloaded.
    // After the commit, not before it as manga does: a chapter a lane saves before the commit lands under the old
    // name, and this moves it. Not cancellable, since a later sync sees no change of name and would strand the file.
    withContext(NonCancellable) {
        downloadRenames.forEach { (old, new) -> novelDownloadManager.renameChapter(novel, old, new) }
    }
    // The source no longer lists these, so their queued downloads could only fail, as the manga sync
    // cancels them too (RemovedChapterQueueConformanceTest).
    novelDownloadManager.cancelDownloads(toDelete.map { it.id })

    // A page is compared with what that page held: chapters filling a page never stored are the back
    // catalogue, whatever other pages the novel has.
    // Rows stored while the novel had one page carry no page number, and they were its first page.
    val hadChapters = when (page) {
        null -> dbChapters.isNotEmpty()
        "1" -> dbChapters.any { it.page == page || it.page.toLongOrNull() == null }
        else -> dbChapters.any { it.page == page }
    }
    // Nor are they new, unless the page opened since the last walk or the novel had nothing stored to compare with.
    val backCatalogue = !hadChapters && !pageOpened && dbChapters.isNotEmpty()
    val excluded = if (toAdd.isEmpty()) emptySet() else novelChapterRepository.getExcludedScanlators(novelId)
    return NovelChapterSyncResult(
        if (backCatalogue) {
            emptyList()
        } else {
            insertedChapters.filterNot {
                it.url in changedOrDuplicateReadUrls || groupsExcluded(it.scanlators, excluded)
            }
        },
        changed = true,
        foundRelease(
            hadChapters,
            toAdd.zip(arrivals).filter { (chapter, _) ->
                chapter.url !in revived.urls && !groupsExcluded(chapter.scanlators, excluded)
            }.map { it.second },
        ),
    )
}

/**
 * A plugin's chapter list as a sync stores it: one row per path, names without the novel's title in
 * front, numbers recognized from the whole list. Anything counting a plugin's list outside a sync
 * counts this, so its numbers match what a commit stores. [novelId] may be -1 for rows that are only
 * counted.
 */
fun List<ChapterItem>.toSourceChapters(novelId: Long, novelTitle: String): List<NovelChapter> =
    numbered(novelTitle, toDrafts(novelId, novelTitle, page = null))

/** The rows a plugin's list becomes before numbering, each holding the number recognition starts from. */
private fun List<ChapterItem>.toDrafts(novelId: Long, novelTitle: String, page: String?): List<NovelChapter> =
    distinctBy { it.path }.mapIndexed { i, item ->
        val draft = item.toNovelChapter(novelId, sourceOrder = i.toLong())
        draft.copy(
            name = with(ChapterSanitizer) { draft.name.sanitize(novelTitle) },
            // A plugin that gives no number lands as 0.0, so only a positive one is the plugin's.
            rawChapterNumber = draft.chapterNumber.takeIf { it > 0.0 } ?: -1.0,
            // A paged sync stamps the transport index; otherwise keep the plugin's own page label.
            page = page ?: draft.page,
        )
    }

/** [chapters] numbered from the whole list: oldest first as plugins list them, reversed for the recognizer. */
private fun numbered(novelTitle: String, chapters: List<NovelChapter>): List<NovelChapter> =
    recognizeChapterNumbers(
        novelTitle,
        chapters.asReversed(),
        nameOf = { it.name },
        numberOf = { it.rawChapterNumber ?: it.chapterNumber },
        withNumber = { chapter, number -> chapter.copy(chapterNumber = number) },
    ).asReversed()

private fun NovelChapter.toStoredChapter(number: Double, mark: CopyMark? = null) =
    StoredChapter(number, read, bookmark, dateFetch, name, scanlator, mark)

private fun NovelChapter.toSyncedChapter() = SyncedChapter(id, url, chapterNumber)
