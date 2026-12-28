package reikai.domain.novel.interactor

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.cache.CoverCache
import kotlinx.coroutines.CancellationException
import logcat.LogPriority
import reikai.data.novel.NovelChapterSyncRules
import reikai.data.novel.refreshNovelFromSource
import reikai.domain.backup.mergedHistory
import reikai.domain.category.GetNovelCategories
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.ChapterNumberOverrideRepository
import reikai.domain.chapter.LocalChapterTombstones
import reikai.domain.chapter.chapterNumberKey
import reikai.domain.chapter.isRecognizedChapterNumber
import reikai.domain.character.CarryCharacterSheet
import reikai.domain.db.Transactions
import reikai.domain.entry.CarryCustomInfo
import reikai.domain.entry.EntryId
import reikai.domain.library.ContentType
import reikai.domain.library.HideSeries
import reikai.domain.library.StoredType
import reikai.domain.migration.MigrationSwapEffects
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelHistoryRepository
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.NovelTrackRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelHistory
import reikai.domain.novel.model.NovelHistoryUpdate
import reikai.domain.novel.model.NovelMigrationFlag
import reikai.domain.novel.model.NovelUpdate
import reikai.domain.novel.model.hasCustomCover
import reikai.domain.readinglog.ReadingLogRepository
import reikai.domain.readinglog.ReadingPaceRepository
import reikai.domain.readinglog.sessionMoves
import reikai.domain.translate.CarryTranslation
import reikai.novel.download.NovelDownloadManager
import reikai.novel.source.NovelSourceManager
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.NoChaptersException
import tachiyomi.domain.library.service.LibraryPreferences
import kotlin.time.Clock

/**
 * Move a favorited novel's state onto a [target] novel from another source, the novel twin of
 * [mihon.domain.migration.usecases.MigrateMangaUseCase], pinned by MigrateEngineConformanceTest.
 * Mostly DB work: per-chapter read, bookmark and progress matched by chapter number, categories, the
 * custom cover and notes when their flags are set, favoriting, tracker links re-pointed to the target,
 * and the merge group kept consistent (the target takes the source's place on [replace], or joins it
 * on copy). Reading history carries with the chapter flag, as Komikku's manga migration does.
 */
@Inject
class MigrateNovelUseCase(
    private val novelChapterRepository: NovelChapterRepository,
    private val getNovelCategories: GetNovelCategories,
    private val novelMergeManager: NovelMergeManager,
    // Deferred: constructing the manager reads the saved download queue from the database, which
    // building a migration need not pay.
    private val novelDownloadManagerProvider: () -> NovelDownloadManager,
    private val updateNovel: UpdateNovel,
    private val coverCache: CoverCache,
    // The repository, not GetNovelTracks, which swallows a failed read into no tracks
    private val novelTrackRepository: NovelTrackRepository,
    private val upsertNovelTrack: UpsertNovelTrack,
    private val sourceManager: NovelSourceManager,
    private val novelRepository: NovelRepository,
    private val libraryPreferences: LibraryPreferences,
    private val syncRules: NovelChapterSyncRules,
    // So the favorite swap and the merge-group rewrite can share one transaction; see below.
    private val transactions: Transactions,
    private val swapEffects: MigrationSwapEffects,
    private val novelHistoryRepository: NovelHistoryRepository,
    private val readingLog: ReadingLogRepository,
    private val readingPace: ReadingPaceRepository,
    private val hideSeries: HideSeries,
    private val carryCustomInfo: CarryCustomInfo,
    private val carryCharacterSheet: CarryCharacterSheet,
    private val carryTranslation: CarryTranslation,
) {

    private val novelDownloadManager: NovelDownloadManager get() = novelDownloadManagerProvider()

    suspend operator fun invoke(
        current: Novel,
        target: Novel,
        flags: Set<NovelMigrationFlag>,
        replace: Boolean,
        /** The caller just fetched the target's chapters, so the refresh below would repeat the
         *  identical request; a novel refresh also walks every chapter page, so it is not cheap. */
        skipTargetRefresh: Boolean = false,
    ) {
        check(current.id != target.id) { "Target is the entry itself" }
        try {
            // Checked before anything is written, and outside the refresh branch below, so the engine
            // fails the same way manga's does whether or not the caller pre-fetched. Inside that branch,
            // which the normal commit path skips, it would let the engine migrate onto a source it
            // cannot resolve and leave the entry unreadable.
            val targetSource = checkNotNull(sourceManager.get(target.source)) {
                "Target source ${target.source} unavailable"
            }
            // Capture the source's merge group up front, before the target is favorited, so it's the
            // source plus its existing siblings, not the target (which shares the title on a clean match).
            val group = novelMergeManager.computeRelatedIds(current.id)

            // Fetch the target's chapters from its source first, so read progress can match onto them
            // (parity with MigrateMangaUseCase.updateMangaFromRemote). This lets the migrate work from any
            // add-path, including browse / global search where the target is a fresh, unsynced row.
            // A refresh failure fails the row, matching manga's getOrThrow contract: migrating onto a
            // target whose chapter list could not be brought up to date would carry read state onto
            // whatever stale rows happen to be there. The row's retry is the recovery path.
            if (!skipTargetRefresh) {
                val _ = refreshNovelFromSource(
                    target,
                    targetSource,
                    novelChapterRepository,
                    novelRepository,
                    libraryPreferences,
                    syncRules,
                    coverCache,
                    novelDownloadManager,
                )
            }

            val targetChapters = novelChapterRepository.getByNovelId(target.id)
            if (targetChapters.isEmpty()) throw NoChaptersException()

            if (NovelMigrationFlag.CHAPTER in flags) {
                val currentChapters = novelChapterRepository.getByNovelId(current.id)
                val carried = computeChapterMigration(currentChapters, targetChapters)
                // One transaction, the twin of the manga carry's repository write, and checked: a
                // half-carried read state is exactly what the Failed row + retry exist to prevent. The
                // check is pinned by MigrateEngineConformanceTest's failed-carry case.
                if (carried.isNotEmpty()) {
                    check(novelChapterRepository.updateAll(carried)) {
                        "Chapter-state carry failed (${current.id} -> ${target.id})"
                    }
                }
                val period = novelHistoryRepository.activity.current
                val history = computeHistoryMigration(
                    currentChapters,
                    targetChapters,
                    novelHistoryRepository.getHistoryByNovelId(current.id),
                    novelHistoryRepository.getHistoryByNovelId(target.id),
                )
                val matched = matchedSourceChapters(currentChapters, targetChapters)
                period.write {
                    check(novelHistoryRepository.upsertAllNovelHistory(history)) {
                        "History carry failed (${current.id} -> ${target.id})"
                    }
                    readingLog.move(ContentType.NOVELS, sessionMoves(matched.toList()))
                }
                // Wherever the fetch dates carry, the hidden marks they are read against do too, as manga.
                val currentNumbers = currentChapters.associate { it.url to it.chapterNumber }
                val targetNumbers = targetChapters.associate { it.url to it.chapterNumber }
                swapEffects.hiddenCarry.await(
                    StoredType.NOVELS,
                    current.source,
                    currentNumbers,
                    target.source,
                    targetNumbers,
                )
                // Only where the target takes the entry's place, which the marks are about, as manga.
                if (replace) {
                    swapEffects.carryCopyMarks(
                        EntryId.Novel(current.id),
                        EntryId.Novel(target.id),
                        currentNumbers,
                        targetNumbers,
                    )
                }
                // The listened share of the history time carried above, so a listened chapter stays one.
                // Word counts stay behind: the target's text is its own, counted when it is next read.
                val listened = readingPace.novelChapterPace(listOf(current.id))
                    .associate { it.chapterId to it.listenedMs }
                period.write {
                    matched.forEach { (targetId, sourceId) ->
                        listened[sourceId]?.takeIf { it > 0 }?.let { readingPace.keepListenedTime(targetId, it) }
                    }
                }
            }

            // Read here, written once the target is in the library, see the group write below
            val categoryIds = if (NovelMigrationFlag.CATEGORY in flags) {
                getNovelCategories.awaitByNovelId(current.id).map { it.id }
            } else {
                null
            }

            // Carry tracker links onto the target, re-pointed to its id (matching manga migration). The
            // source's own track rows are left intact, which is correct for a Copy. Checked, and the read
            // throws, so a dropped link or a failed read fails the row before the swap.
            val carried = novelTrackRepository.getTracksByNovelId(current.id).map { it.copy(novelId = target.id) }
            check(upsertNovelTrack.awaitAll(carried)) {
                "Tracker carry failed (${current.id} -> ${target.id})"
            }

            if (NovelMigrationFlag.COVER in flags && current.hasCustomCover(coverCache)) {
                coverCache.getCustomCoverFile(EntryId.Novel(current.id)).inputStream().use { input ->
                    coverCache.setCustomCoverToCache(EntryId.Novel(target.id), input)
                }
                // Bump the target's coverLastModified so coil reloads, mirroring NovelCoverViewModel.
                updateNovel.awaitUpdateCoverLastModified(target.id)
            }
            // Before the swap, as manga, so a failed write fails the row with the library untouched.
            if (NovelMigrationFlag.CUSTOM_INFO in flags) {
                carryCustomInfo.await(EntryId.Novel(current.id), EntryId.Novel(target.id))
            }

            // The favorite swap and the merge-group rewrite are ONE unit of work, with the swap
            // genuinely last inside it, matching manga. As two transactions with a suspension
            // point between them, a batch the user cancelled could commit the swap and never reach
            // the rewrite, leaving the source out of the library but still in the group,
            // feeding chapters into it while invisible there and unreachable to unmerge. Everything
            // above touches only satellite state, so a failure there leaves both entries' library
            // membership untouched.
            val currentUpdate = NovelUpdate(current.id) {
                favoriteAt = null
            }.takeIf { replace }
            val targetUpdate = NovelUpdate(target.id) {
                // Inherit the source's added-date on a replace, else stamp now, matching manga migration.
                favoriteAt = current.favoriteAt?.takeIf { replace } ?: Clock.System.now()
                // Carry the chapter-list (sort/filter/display) and reader (orientation) flags onto
                // the target unconditionally, matching manga migration.
                chapterFlags = current.chapterFlags
                viewerFlags = current.viewerFlags
                if (NovelMigrationFlag.NOTES in flags && current.notes.isNotBlank()) notes = current.notes
            }
            swapEffects.swapping(EntryId.Novel(target.id), transactions) {
                // In the swap's transaction, so a failed swap takes the copied sheet back with it
                if (NovelMigrationFlag.NOTES in flags) {
                    carryCharacterSheet.await(EntryId.Novel(current.id), EntryId.Novel(target.id))
                    carryTranslation.await(EntryId.Novel(current.id), EntryId.Novel(target.id))
                }
                hideSeries.keepAcrossSwap(EntryId.Novel(current.id), EntryId.Novel(target.id), replace) {
                    // Keep the merge consistent: the target takes the source's place in the group on a
                    // replace, or joins it on a copy.
                    if (replace) {
                        novelMergeManager.replaceInGroup(current.id, target.id)
                    } else if (group.size > 1) {
                        novelMergeManager.merge(group.toList() + target.id)
                    }
                    // The repository swallows into a Boolean; a false MUST fail the row, or a half swap
                    // could drop the entry from the library with the row reading Migrated. Throwing here
                    // rolls the group rewrite back with it, which is the point of the shared transaction.
                    check(novelRepository.updateAll(listOfNotNull(currentUpdate, targetUpdate))) {
                        "Migration favorite swap failed (${current.id} -> ${target.id})"
                    }
                }
            }
            swapEffects.afterSwap(
                EntryId.Novel(current.id),
                EntryId.Novel(target.id),
                replace,
                categoryIds,
                settingsOwner = group.first(),
                carriedChapters = NovelMigrationFlag.CHAPTER in flags,
            ) {
                if (NovelMigrationFlag.REMOVE_DOWNLOAD in flags) {
                    novelDownloadManager.awaitDeleteNovel(current)
                }
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            // Rethrown after logging, matching manga migration: a caller that shows per-row outcomes
            // has to be able to tell a failure from a success.
            logcat(LogPriority.ERROR, e) { "Novel migration failed (${current.id} -> ${target.id})" }
            throw e
        }
    }
}

/**
 * Pure core: given the source novel's chapters and the target's, return the target chapters whose
 * read, bookmark, progress or dateFetch should change. A target chapter takes its matched (same
 * number) source chapter's state, and every target chapter at or below the highest read source number
 * is marked read, mirroring Mihon's `maxChapterRead` sweep. Unrecognized numbers are skipped.
 * PROGRESS ONLY EVER RISES: read and position are merged, never overwritten, so migrating onto a
 * target already in the library cannot un-read it. [NovelChapter.bookmark] is deliberately NOT merged.
 */
internal fun computeChapterMigration(
    currentChapters: List<NovelChapter>,
    targetChapters: List<NovelChapter>,
): List<NovelChapter> {
    val maxReadNumber = currentChapters
        .filter { it.read && isRecognizedChapterNumber(it.chapterNumber) }
        .maxOfOrNull { it.chapterNumber }

    return targetChapters.mapNotNull { target ->
        if (!isRecognizedChapterNumber(target.chapterNumber)) return@mapNotNull null

        val match = currentChapters.sameNumberAs(target)
        var read = target.read || match?.read == true
        val bookmark = if (match != null) match.bookmark else target.bookmark
        val progress = maxOf(target.lastTextProgress, match?.lastTextProgress ?: 0L)
        // dateFetch carries too (manga parity): without it every migrated chapter reads as
        // freshly fetched and floods recency-ordered surfaces.
        val dateFetch = if (match != null) match.dateFetch else target.dateFetch
        if (maxReadNumber != null && chapterNumberKey(target.chapterNumber) <= chapterNumberKey(maxReadNumber)) {
            read = true
        }

        if (read == target.read && bookmark == target.bookmark && progress == target.lastTextProgress &&
            dateFetch == target.dateFetch
        ) {
            null
        } else {
            target.copy(read = read, bookmark = bookmark, lastTextProgress = progress, dateFetch = dateFetch)
        }
    }
}

/**
 * Each target chapter with a recognized number takes the reading history of the source chapter with the
 * same number, as the manga engine's carry does (MigrateEngineConformanceTest pins the two). A row with
 * no read time carries nothing, and one merges onto the target's own through [mergedHistory], so a retry
 * adds no time and a later read on the target stays.
 */
internal fun computeHistoryMigration(
    currentChapters: List<NovelChapter>,
    targetChapters: List<NovelChapter>,
    currentHistory: List<NovelHistory>,
    targetHistory: List<NovelHistory>,
): List<NovelHistoryUpdate> {
    val historyByChapter = currentHistory.associateBy { it.chapterId }
    val targetHistoryByChapter = targetHistory.associateBy { it.chapterId }
    return matchedSourceChapters(currentChapters, targetChapters).mapNotNull { (targetId, sourceId) ->
        val history = historyByChapter[sourceId] ?: return@mapNotNull null
        val readAt = history.readAt ?: return@mapNotNull null
        val stored = targetHistoryByChapter[targetId]
        val (mergedReadAt, addedDuration) =
            mergedHistory(readAt, history.readDuration, stored?.readAt, stored?.readDuration ?: 0L)
        // Never null here, since the incoming read has a time
        NovelHistoryUpdate(targetId, mergedReadAt ?: readAt, addedDuration)
    }
}

/** Each recognized target chapter's id to the id of the source chapter it carries state from. */
internal fun matchedSourceChapters(
    currentChapters: List<NovelChapter>,
    targetChapters: List<NovelChapter>,
): Map<Long, Long> = targetChapters
    .filter { isRecognizedChapterNumber(it.chapterNumber) }
    .mapNotNull { target -> currentChapters.sameNumberAs(target)?.let { target.id to it.id } }
    .toMap()

/** The source chapter a recognized [target] carries state from: the one with the same number. */
private fun List<NovelChapter>.sameNumberAs(target: NovelChapter): NovelChapter? =
    firstOrNull { chapterNumberKey(it.chapterNumber) == chapterNumberKey(target.chapterNumber) }
