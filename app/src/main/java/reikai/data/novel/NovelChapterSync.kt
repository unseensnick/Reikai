package reikai.data.novel

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import reikai.domain.chapter.ArrivingChapter
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.ChapterNumberOverride
import reikai.domain.chapter.ChapterNumberOverrideRepository
import reikai.domain.chapter.ChapterRefreshDeferred
import reikai.domain.chapter.LocalChapterTombstones
import reikai.domain.chapter.StoredChapter
import reikai.domain.chapter.SyncedChapter
import reikai.domain.chapter.appliedTo
import reikai.domain.chapter.applyArrivals
import reikai.domain.chapter.chapterArrivals
import reikai.domain.chapter.commitRefresh
import reikai.domain.chapter.confirmLocalRemovals
import reikai.domain.chapter.distinctChapters
import reikai.domain.chapter.foundRelease
import reikai.domain.chapter.groupsExcluded
import reikai.domain.chapter.prepareRefresh
import reikai.domain.chapter.recognizeChapterNumbers
import reikai.domain.library.StoredType
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelUpdate
import reikai.novel.download.NovelDownloadManager
import reikai.novel.host.ChapterItem
import reikai.novel.host.isPartialListing
import reikai.novel.local.LocalNovelSource
import reikai.translate.around
import tachiyomi.data.chapter.ChapterSanitizer
import tachiyomi.domain.chapter.model.NoChaptersException
import tachiyomi.domain.library.service.LibraryPreferences
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock

/**
 * A [page] sync re-tags chapters that moved in place. Only chapters confirmed on this page or
 * in a walk from [walkFrom] can supply read state. [keepUnlisted] also accepts partial lists.
 * [holdChanges]: leave a relabelled chapter as stored when the list is incomplete. Without it the sync asks
 * for the full list instead, which only a page walk can fetch.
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
    walkFrom: Long? = null,
    beforeWrite: suspend () -> Unit = {},
    keepUnlisted: Boolean = false,
    unknownTotal: Boolean = false,
    holdChanges: Boolean = true,
): NovelChapterSyncResult =
    // One sync of a novel at a time: each renumbers every stored page from the list it read, so a details page
    // fetch beside an update walk wrote back the order the other had already moved.
    syncLocks.computeIfAbsent(novel.id) { Mutex() }.withLock {
        syncUnlocked(
            rawSourceChapters, novel, novelChapterRepository, novelRepository, libraryPreferences, syncRules,
            page, pageOpened, novelDownloadManager, walkFrom, beforeWrite,
            keepUnlisted || rawSourceChapters.isPartialListing, unknownTotal, holdChanges,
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
    walkFrom: Long?,
    beforeWrite: suspend () -> Unit,
    keepUnlisted: Boolean,
    unknownTotal: Boolean,
    holdChanges: Boolean,
): NovelChapterSyncResult {
    if (rawSourceChapters.isEmpty()) throw NoChaptersException()

    val novelId = novel.id
    require(novelId > 0L) { "syncChaptersWithNovelSource requires a persisted novel (id > 0)" }

    val (numberOverrides, copyMarks, tombstones, hiddenCarry) = syncRules
    val dbChapters = novelChapterRepository.getByNovelId(novelId)

    val dbByUrl = dbChapters.associateBy { it.url }
    val isLocal = LocalNovelSource.isLocal(novel.source)
    val conflicts = mutableSetOf<String>()
    val drafts = rawSourceChapters.toDrafts(
        novelId,
        novel.title,
        page,
        if (isLocal) emptyMap() else dbByUrl,
        conflicts.takeUnless { isLocal },
        known = { isLocal || it in dbByUrl },
    )
    if (drafts.isEmpty() && conflicts.isNotEmpty()) throw ChapterRefreshDeferred()
    val draftUrls = drafts.mapTo(HashSet()) { it.url }
    // A page sync numbers the novel's whole stored list with its page in place, in page then listing
    // order, so a chapter at a page edge reads as one list reads it, whichever page arrived first. Its
    // source order is the place in that list too: a plugin's index restarts on every page, and every
    // reading order (details, reader, stitch) sorts by source order alone.
    val pages = when {
        walkFrom != null -> drafts.mapTo(HashSet()) { it.page }
        page?.toLongOrNull() != null -> setOf(page)
        else -> emptySet()
    }
    val listed = when {
        keepUnlisted && walkFrom == null -> drafts.placedAmong(
            dbChapters,
            numbered(novel.title, drafts).first().chapterNumber,
        )
        pages.isEmpty() -> drafts
        else ->
            dbChapters.filter { it.url !in draftUrls && it.page !in pages && it.page.toLongOrNull() != null }
                .plus(drafts)
                .sortedWith(compareBy({ it.page.toLong() }, { it.sourceOrder }))
                .mapIndexed { i, chapter -> chapter.copy(sourceOrder = i.toLong()) }
    }
    // A number the user corrected replaces the source's, by the rule the manga sync applies too.
    val overrides = numberOverrides.getByOwner(StoredType.NOVELS, novelId)
    val overridden = overrides.appliedTo(
        numbered(novel.title, listed, overrides),
        urlOf = { it.url },
        numberOf = { it.chapterNumber },
        withNumber = { chapter, number -> chapter.copy(chapterNumber = number) },
    )
    val (sourceChapters, aroundPage) = overridden.chapters.partition { it.url in draftUrls }

    val toAdd = mutableListOf<NovelChapter>()
    val toChange = mutableListOf<NovelChapter>()
    // (old, new) pairs for chapters whose title changed; their downloaded file is renamed post-commit.
    val downloadRenames = mutableListOf<Pair<NovelChapter, NovelChapter>>()

    // A novel stores a url once (51.sqm merged the copies earlier page-scoped syncs left)
    // A local group member's folder or book gone from the local folder could not be read, so its rows stay as they
    // are; a local book's chapter whose file is still there fails the refresh, as a local manga's does.
    val complete = page == null && !keepUnlisted
    val unlisted = if (complete) dbChapters.filterNot { it.url in draftUrls || it.url in conflicts } else emptyList()
    // A new link on these pages named or numbered like a chapter now missing from them may be that chapter, moved
    val doubtful = hashSetOf<String>()
    if (walkFrom != null && !complete && draftUrls.any { it !in dbByUrl }) {
        val missing = dbChapters.filter { it.url !in draftUrls && (it.page.toLongOrNull() ?: 1L).toString() in pages }
        if (missing.isNotEmpty()) {
            val labels = missing.mapTo(hashSetOf()) { it.name }
            // As the source counts them, which is what the new links are compared by
            val numbers = missing.mapTo(hashSetOf()) { overrides[it.url]?.sourceNumber ?: it.chapterNumber }
            if (!unknownTotal) {
                sourceChapters.filter { it.url !in dbByUrl && (it.name in labels || it.chapterNumber in numbers) }
                    .mapTo(doubtful) { it.url }
            }
            if (draftUrls.none { it in dbByUrl } || (doubtful.isNotEmpty() && !holdChanges)) {
                throw ChapterRefreshDeferred(needsFullListing = true)
            }
        }
    }
    val remote = overridden.prepareRefresh(
        isLocal, syncRules.recovery, StoredType.NOVELS, novelId, novel.source, novel.url, complete,
        unlisted, dbByUrl, overrides,
        { it.id }, { it.url }, { it.name }, { it.chapterNumber }, { it.scanlators }, { it.sourceOrder },
        credit = { it.scanlator },
        match = { it.match },
        rawNumber = { it.rawChapterNumber },
        page = { it.page },
        deferIncomplete = !unknownTotal && !holdChanges,
        recoveryPreferences = syncRules.recoveryPreferences.takeIf { conflicts.isEmpty() },
    )
    val toDelete = tombstones.confirmLocalRemovals(
        StoredType.NOVELS,
        isLocal,
        novel.url,
        unlisted,
        draftUrls,
    ) { it.toSyncedChapter() }
    beforeWrite()
    val corrections = overridden.moved.filterNot {
        remote?.skip(it.url) == true || remote?.replace(it.url) == true ||
            remote?.keepLabel(it.url) == true
    }

    val managedUrls = mutableSetOf<String>()
    for (sourceChapter in sourceChapters) {
        if (sourceChapter.url in managedUrls || remote?.skip(sourceChapter.url) == true) continue
        if (sourceChapter.url in doubtful) continue
        managedUrls += sourceChapter.url

        val dbChapter = dbByUrl[sourceChapter.url]?.takeUnless { remote?.replace(sourceChapter.url) == true }
        if (dbChapter == null) {
            val supplied = remote?.sourceNumber(sourceChapter.url)
            toAdd.add(if (supplied == null) sourceChapter else sourceChapter.copy(chapterNumber = supplied))
            continue
        }
        // A source that stops dating a chapter or naming its group keeps the stored value, as manga's
        // coalescing update does.
        val updated = if (remote?.keepLabel(sourceChapter.url) == true) {
            dbChapter.copy(
                dateUpload = sourceChapter.dateUpload ?: dbChapter.dateUpload,
                page = sourceChapter.page,
                sourceOrder = sourceChapter.sourceOrder,
            )
        } else {
            dbChapter.copy(
                name = sourceChapter.name,
                dateUpload = sourceChapter.dateUpload ?: dbChapter.dateUpload,
                chapterNumber = sourceChapter.chapterNumber,
                sourceOrder = sourceChapter.sourceOrder,
                page = sourceChapter.page,
                scanlator = sourceChapter.scanlator ?: dbChapter.scanlator,
                scanlators = sourceChapter.scanlators.ifEmpty { dbChapter.scanlators },
                rawChapterNumber = sourceChapter.rawChapterNumber,
            )
        }.withLanguageOf(sourceChapter)
        // A number first learned is no change, or the first refresh after an update would mark every series as updated
        val known = dbChapter.copy(rawChapterNumber = dbChapter.rawChapterNumber ?: updated.rawChapterNumber)
        if (updated != known || sourceChapter.details.differsFrom(dbChapter.details)) {
            toChange.add(updated.copy(details = sourceChapter.details))
            // A re-titled chapter changes its stable-name download path; queue its file rename below.
            if (dbChapter.name != updated.name) downloadRenames += dbChapter to updated
        }
    }
    // A chapter on another page that the page in place renumbered or moved.
    if (!complete) {
        aroundPage.forEach { chapter ->
            if (remote?.skip(chapter.url) == true) return@forEach
            val dbChapter = dbByUrl.getValue(chapter.url)
            if (chapter.chapterNumber != dbChapter.chapterNumber || chapter.sourceOrder != dbChapter.sourceOrder) {
                toChange.add(dbChapter.copy(chapterNumber = chapter.chapterNumber, sourceOrder = chapter.sourceOrder))
            }
        }
    }

    val learned = buildMap {
        for (chapter in sourceChapters) {
            val stored = dbByUrl[chapter.url] ?: continue
            if (remote?.holds(chapter.url) == true) continue
            if (stored.rawChapterNumber == null) chapter.rawChapterNumber?.let { put(chapter.url, it) }
        }
    }
    if (toAdd.isEmpty() && toDelete.isEmpty() && toChange.isEmpty() && remote?.changed != true) {
        numberOverrides.updateSourceNumbers(StoredType.NOVELS, novelId, corrections)
        novelChapterRepository.keepRawNumbers(novelId, learned)
        return NovelChapterSyncResult.UNCHANGED
    }

    val now = Clock.System.now()
    val markDuplicateAsRead = libraryPreferences.markDuplicateReadChapterAsRead.get()
        .contains(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_NEW)
    // The user's copy marks bend the rule as they do in the reader; read only when the rule runs.
    val marks = if (markDuplicateAsRead) copyMarks.loadedMarks(StoredType.NOVELS, novelId) else emptyMap()
    // Plugins list oldest first and the kernel reads newest first, as manga sources list, so the newest
    // arrival takes the latest fetch date.
    val arrivals = chapterArrivals(
        added = toAdd.asReversed().map {
            ArrivingChapter(
                it.chapterNumber,
                it.read || (markDuplicateAsRead && marks[it.url] == null && remote?.carryRead(it.url) == true),
                it.bookmark,
                it.dateUpload,
                it.name,
                it.scanlator,
                marks[it.url],
                allowDuplicate = remote?.keepUnread(it.url) != true,
                quiet = remote?.quiet(it.url) == true,
                match = it.match,
            )
        },
        stored = buildList {
            if (!markDuplicateAsRead || toAdd.isEmpty()) return@buildList
            for (row in sourceChapters) {
                if (remote?.skip(row.url) == true || remote?.replace(row.url) == true) continue
                val old = dbByUrl[row.url] ?: continue
                val credit = row.scanlator ?: old.scanlator
                val label = if (remote?.keepLabel(row.url) == true) old else row
                add(StoredChapter(label.chapterNumber, old.read, label.name, credit, marks[row.url], old.match))
            }
            // Other pages can rule out a match, but cannot supply read state.
            if (!complete) {
                for (row in dbChapters) {
                    if (row.url !in
                        draftUrls
                    ) {
                        add(StoredChapter(row.chapterNumber, read = false, name = row.name, match = row.match))
                    }
                }
            }
        },
        markDuplicateAsRead = markDuplicateAsRead,
        now = now,
    ).asReversed()
    val changedOrDuplicateReadUrls = mutableSetOf<String>()
    val updatedToAdd = toAdd.applyArrivals(arrivals, changedOrDuplicateReadUrls, NovelChapter::url) {
            chapter,
            arrival,
        ->
        chapter.copy(
            dateFetch = arrival.dateFetch,
            dateUpload = arrival.dateUpload,
            read = arrival.read,
            bookmark = arrival.bookmark,
        )
    }

    // A local book keeps a removed chapter's reading state and gives it back when the chapter returns, in
    // the write's own transaction; a chapter that came back is not new.
    val revived = withContext(NonCancellable) {
        val result = syncRules.translationLinks.around(StoredType.NOVELS, novelId) {
            tombstones.around(
                StoredType.NOVELS,
                novelId,
                isLocal,
                removed = toDelete.map { it.toSyncedChapter() },
                arriving = updatedToAdd.map { it.toSyncedChapter() },
            ) {
                remote.commitRefresh { held ->
                    changedOrDuplicateReadUrls += held
                    val additions = if (held.isEmpty()) {
                        updatedToAdd
                    } else {
                        updatedToAdd +
                            sourceChapters.filter { it.url in held }.map {
                                it.copy(
                                    dateFetch = now,
                                    read = false,
                                    bookmark = false,
                                    chapterNumber = remote?.sourceNumber(it.url) ?: it.chapterNumber,
                                )
                            }
                    }
                    numberOverrides.updateSourceNumbers(StoredType.NOVELS, novelId, corrections)
                    // A chapter moved to a new link keeps its row, but what the source tells of it belongs to the link
                    val moved = sourceChapters.filter { remote?.moved(it.url) == true && it.url !in held }
                        .associateBy { it.url }
                    val retold = if (moved.isEmpty()) {
                        emptyList()
                    } else {
                        novelChapterRepository.getByNovelId(novelId).mapNotNull { row ->
                            val told = moved[row.url]?.let { row.withLanguageOf(it).copy(details = it.details) }
                            told?.takeIf { it != row }
                        }
                    }
                    novelChapterRepository.updateFromRemote(toDelete.map { it.id }, additions, toChange + retold)
                }
            }
        }
        // Both formats commit the release ownership first. Finish immediately because another sync
        // would see the new label and have no reason to move a download still under the old name.
        hiddenCarry.revived(StoredType.NOVELS, novel.source, result.origins)
        if (downloadRenames.isNotEmpty()) {
            // A protected title folder can have vetoed the requested rename in beforeWrite.
            val storedOwner = novelRepository.getById(novelId) ?: return@withContext result
            downloadRenames.forEach { (old, new) -> novelDownloadManager.renameChapter(storedOwner, old, new) }
        }
        result
    }
    val insertedChapters = revived.result
    novelChapterRepository.keepRawNumbers(novelId, learned)
    changedOrDuplicateReadUrls += revived.urls

    // novels.last_update tracks the last time the chapter list changed at all; only on a real change.
    val _ = novelRepository.update(NovelUpdate(novel.id) { lastUpdate = now })

    // The source no longer lists these, so their queued downloads could only fail, as the manga sync
    // cancels them too (RemovedChapterQueueConformanceTest).
    novelDownloadManager.cancelDownloads(toDelete.map { it.id })

    // A page is compared with what that page held: chapters filling a page never stored are the back
    // catalogue, whatever other pages the novel has.
    // Rows stored while the novel had one page carry no page number, and they were its first page.
    val storedPages = if (pages.isEmpty()) {
        emptySet()
    } else {
        dbChapters.mapTo(HashSet()) { it.page.toLongOrNull() ?: 1L }
    }
    fun hadChapters(chapter: NovelChapter) = if (pages.isEmpty()) {
        dbChapters.isNotEmpty()
    } else {
        (chapter.page.toLongOrNull() ?: 1L) in storedPages
    }

    val excluded = if (toAdd.isEmpty()) emptySet() else novelChapterRepository.getExcludedScanlators(novelId)
    return NovelChapterSyncResult(
        insertedChapters.filterNot { chapter ->
            val opened = pageOpened || (walkFrom != null && (chapter.page.toLongOrNull() ?: 1L) > maxOf(1L, walkFrom))
            val backCatalogue = !hadChapters(chapter) && !opened && dbChapters.isNotEmpty()
            backCatalogue || chapter.url in changedOrDuplicateReadUrls ||
                groupsExcluded(chapter.scanlators, chapter.match.language, excluded)
        },
        changed = true,
        foundRelease(
            dbChapters.isNotEmpty(),
            toAdd.zip(arrivals).filter { (chapter, _) ->
                hadChapters(chapter) && chapter.url !in revived.urls && remote?.quiet(chapter.url) != true &&
                    !groupsExcluded(chapter.scanlators, chapter.match.language, excluded)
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
fun List<ChapterItem>.toSourceChapters(
    novelId: Long,
    novelTitle: String,
    conflicts: MutableSet<String>? = null,
): List<NovelChapter> = numbered(novelTitle, toDrafts(novelId, novelTitle, page = null, conflicts = conflicts))

/** The rows a plugin's list becomes before numbering, each holding the number recognition starts from. */
private fun List<ChapterItem>.toDrafts(
    novelId: Long,
    novelTitle: String,
    page: String?,
    stored: Map<String, NovelChapter> = emptyMap(),
    conflicts: MutableSet<String>? = null,
    known: (String) -> Boolean = { true },
): List<NovelChapter> =
    distinctChapters({ it.path }, { it.chapterNumber?.takeIf { value -> value > 0.0 } }, conflicts, known) {
        with(ChapterSanitizer) { it.name.sanitize(novelTitle) }
    }.mapIndexed { i, item ->
        val draft = item.toNovelChapter(novelId, sourceOrder = i.toLong())
        val name = with(ChapterSanitizer) { draft.name.sanitize(novelTitle) }
        // A plugin can omit the number temporarily. Keep the evidence for an unchanged release.
        val raw = draft.chapterNumber.takeIf { it > 0.0 }
            ?: stored[draft.url]?.takeIf { it.name == name }?.rawChapterNumber?.takeIf { it > 0.0 }
        draft.copy(
            name = name,
            rawChapterNumber = raw ?: -1.0,
            // A paged sync stamps the transport index; otherwise keep the plugin's own page label.
            page = page ?: draft.page,
        )
    }

/**
 * [chapters] numbered from the whole list: oldest first as plugins list them, reversed for the recognizer. One whose
 * source number is unknown starts from the number it shows, or from the one its correction in [overrides] replaced.
 */
private fun numbered(
    novelTitle: String,
    chapters: List<NovelChapter>,
    overrides: Map<String, ChapterNumberOverride> = emptyMap(),
): List<NovelChapter> =
    recognizeChapterNumbers(
        novelTitle,
        chapters.asReversed(),
        nameOf = { it.name },
        numberOf = { it.rawChapterNumber ?: overrides[it.url]?.sourceNumber ?: it.chapterNumber },
        withNumber = { chapter, number -> chapter.copy(chapterNumber = number) },
    ).asReversed()

private fun NovelChapter.toSyncedChapter() = SyncedChapter(id, url)

/** This stored chapter in the language [source] names, the stored one where it names none. */
private fun NovelChapter.withLanguageOf(source: NovelChapter) =
    copy(match = match.copy(language = source.match.language ?: match.language))
