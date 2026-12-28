package mihon.domain.migration.usecases

import dev.zacsweers.metro.Inject
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.manga.model.hasCustomCover
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.CancellationException
import logcat.LogPriority
import mihon.domain.migration.models.MigrationFlag
import mihon.domain.source.interactor.UpdateMangaFromRemote
import reikai.domain.backup.mergedHistory // RK
import reikai.domain.chapter.chapterNumberKey
import reikai.domain.character.CarryCharacterSheet // RK
import reikai.domain.db.Transactions
import reikai.domain.entry.CarryCustomInfo // RK
import reikai.domain.entry.EntryId // RK
import reikai.domain.library.ContentType // RK
import reikai.domain.library.HideSeries // RK
import reikai.domain.library.StoredType
import reikai.domain.manga.MangaMergeManager
import reikai.domain.migration.MigrationSwapEffects // RK
import reikai.domain.readinglog.ReadingLogRepository // RK
import reikai.domain.readinglog.sessionMoves // RK
import reikai.domain.translate.CarryTranslation // RK
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.model.NoChaptersException // RK
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.history.interactor.GetHistory // RK
import tachiyomi.domain.history.model.HistoryUpdate // RK
import tachiyomi.domain.history.repository.HistoryRepository // RK
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.track.repository.TrackRepository // RK
import kotlin.time.Clock

@Inject
class MigrateMangaUseCase(
    // RK: MigrationSwapEffects removes downloads after the swap commits.
    private val sourcePreferences: SourcePreferences,
    private val trackerManager: TrackerManager,
    private val sourceManager: SourceManager,
    private val downloadManager: DownloadManager,
    private val updateManga: UpdateManga,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val updateChapter: UpdateChapter,
    private val getCategories: GetCategories,
    // RK: setMangaCategories moved to MigrationSwapEffects, which files the target's whole group.
    // RK: getTracks dropped: the repository throws where GetTracks and UpsertTrack swallow; see the track carry.
    private val trackRepository: TrackRepository,
    private val coverCache: CoverCache,
    private val updateMangaFromRemote: UpdateMangaFromRemote,
    // RK: keeps migration merge-aware.
    private val mangaMergeManager: MangaMergeManager,
    // RK: the repository, not UpdateChapter, because that interactor logs and swallows; the carry
    // has to be able to fail the row. Same reason the novel engine checks its own carry.
    private val chapterRepository: ChapterRepository,
    // RK: so the favorite swap and the merge-group rewrite can share one transaction; see below.
    private val transactions: Transactions,
    // RK: the steps after the swap commits, shared with the novel engine.
    private val swapEffects: MigrationSwapEffects,
    // RK: reading history carries onto the matched chapters, as Komikku's migration does.
    private val getHistory: GetHistory,
    private val historyRepository: HistoryRepository,
    private val readingLog: ReadingLogRepository, // RK: and so does its reading log
    private val hideSeries: HideSeries, // RK: a replace keeps the series hidden from the library
    private val carryCustomInfo: CarryCustomInfo, // RK: the Edit info row, behind its own option
    private val carryCharacterSheet: CarryCharacterSheet, // RK: the character sheet, under the notes option
    private val carryTranslation: CarryTranslation, // RK: the glossary, with the sheet
) {
    private val enhancedServices by lazy { trackerManager.trackers.filterIsInstance<EnhancedTracker>() }

    // RK: flags may be passed as a value so concurrent migrations can't read each other's set out of
    // the shared preference; skipTargetRefresh lets a caller that just fetched the target's chapters
    // say so, instead of paying the source for the identical request again. Both default to
    // upstream's behavior, so upstream's own call sites are unchanged.
    suspend operator fun invoke(
        current: Manga,
        target: Manga,
        replace: Boolean,
        flags: Set<MigrationFlag> = sourcePreferences.migrationFlags.get(),
        skipTargetRefresh: Boolean = false,
    ) {
        // RK: both guards are the engine's own, not the caller's. Upstream returned silently when the
        // target source was missing, and never checked for a self-target at all, so a caller that
        // forgot either check got a migration reporting success with nothing done. A self-target
        // would also put favorite=false and favorite=true for one row into the same swap.
        check(current.id != target.id) { "Target is the entry itself" }
        val targetSource = checkNotNull(sourceManager.get(target.source)) {
            "Target source ${target.source} unavailable"
        }
        val currentSource = sourceManager.get(current.source)

        try {
            // RK: capture the source's merge group before the target is favorited, so it's the source
            // plus its existing siblings (not the target, which shares the title on a clean match).
            val mergeGroup = mangaMergeManager.computeRelatedIds(current.id)

            // RK: guarded, see skipTargetRefresh above.
            if (!skipTargetRefresh) {
                val _ = updateMangaFromRemote(target, fetchChapters = true).getOrThrow()
            }
            // RK: a local target may list none without failing, and would replace a series that has them
            if (getChaptersByMangaId.await(target.id).isEmpty()) throw NoChaptersException()

            // Update chapters read, bookmark and dateFetch
            if (MigrationFlag.CHAPTER in flags) {
                val prevMangaChapters = getChaptersByMangaId.await(current.id)
                val mangaChapters = getChaptersByMangaId.await(target.id)

                val maxChapterRead = prevMangaChapters
                    .filter { it.read }
                    .maxOfOrNull { it.chapterNumber }

                // RK --> each matched chapter takes the source chapter's reading history, as
                // Komikku's migration does, so the Last read sort and History follow the entry.
                // Merged onto the target's own through mergedHistory, so a retry adds no time.
                val period = historyRepository.activity.current
                val prevHistory = getHistory.await(current.id).associateBy { it.chapterId }
                val targetHistory = getHistory.await(target.id).associateBy { it.chapterId }
                val historyUpdates = mutableListOf<HistoryUpdate>()
                val sessionSources = mutableListOf<Pair<Long, Long>>()
                // RK <--

                val chapterUpdates = mangaChapters
                    .filter { it.isRecognizedNumber }
                    .map { mangaChapter ->
                        // RK --> as merging compares them: a source's own 10.1 is a widened float, a parsed one a double
                        val prevChapter = prevMangaChapters.find {
                            it.isRecognizedNumber &&
                                chapterNumberKey(it.chapterNumber) == chapterNumberKey(mangaChapter.chapterNumber)
                        }
                        // RK <--

                        // RK --> each matched chapter takes the source chapter's reading history
                        if (prevChapter != null) sessionSources += mangaChapter.id to prevChapter.id
                        prevChapter?.let { prevHistory[it.id] }?.let { history ->
                            val readAt = history.readAt ?: return@let
                            val stored = targetHistory[mangaChapter.id]
                            val (mergedReadAt, addedDuration) = mergedHistory(
                                readAt,
                                history.readDuration,
                                stored?.readAt,
                                stored?.readDuration ?: 0L,
                            )
                            // Never null here, since the incoming read has a time
                            historyUpdates += HistoryUpdate(mangaChapter.id, mergedReadAt ?: readAt, addedDuration)
                        }
                        // RK <--

                        ChapterUpdate(mangaChapter.id) {
                            if (prevChapter != null) {
                                dateFetch = prevChapter.dateFetch
                                bookmark = prevChapter.bookmark
                                // RK: the page position carries as the novel engine's does, and only
                                // ever rises; MigrateEngineConformanceTest pins both engines.
                                lastPageRead = maxOf(mangaChapter.lastPageRead, prevChapter.lastPageRead)
                            }

                            // RK: compared by the key too, so the last chapter read is reached
                            if (maxChapterRead != null &&
                                chapterNumberKey(mangaChapter.chapterNumber) <= chapterNumberKey(maxChapterRead)
                            ) {
                                read = true
                            }
                        }
                    }
                // RK: straight to the repository (one transaction, throws on failure) where upstream
                // went through UpdateChapter, which logs and swallows. A half-carried read state is
                // what the Failed row and its retry exist to prevent. Runs before the downloads are
                // deleted, so a retry after this throws heals everything.
                chapterRepository.updateAll(chapterUpdates)
                // RK --> a clear during the chapter carry retires the history read above
                period.write {
                    historyRepository.upsertAllHistory(historyUpdates)
                    readingLog.move(ContentType.MANGA, sessionMoves(sessionSources))
                }
                // RK <--
                // RK --> wherever the fetch dates carry, the hidden marks they are read against do too
                val prevNumbers = prevMangaChapters.associate { it.url to it.chapterNumber }
                val numbers = mangaChapters.associate { it.url to it.chapterNumber }
                swapEffects.hiddenCarry.await(
                    StoredType.MANGA,
                    current.source.toString(),
                    prevNumbers,
                    target.source.toString(),
                    numbers,
                )
                // Only where the target takes the entry's place, which the marks are about
                if (replace) {
                    swapEffects.carryCopyMarks(
                        EntryId.Manga(current.id),
                        EntryId.Manga(target.id),
                        prevNumbers,
                        numbers,
                    )
                }
                // RK <--
            }

            // Update categories
            // RK: read here, written once the target is in the library, see the group write below
            val categoryIds = if (MigrationFlag.CATEGORY in
                flags
            ) {
                getCategories.await(current.id).map { it.id }
            } else {
                null
            }

            // Update track
            trackRepository.getTracksByMangaId(current.id).mapNotNull { track ->
                // RK: a failed read fails the row
                val updatedTrack = track.copy(mangaId = target.id)

                val service = enhancedServices
                    .firstOrNull { it.isTrackFrom(updatedTrack, current, currentSource) }

                if (service != null) {
                    service.migrateTrack(updatedTrack, target, targetSource)
                } else {
                    updatedTrack
                }
            }
                .takeIf { it.isNotEmpty() }
                // RK: throws on failure, so a dropped tracker link fails the row before the swap
                ?.let { trackRepository.upsertAll(it) }

            // Update custom cover (recheck if custom cover exists)
            if (MigrationFlag.CUSTOM_COVER in flags && current.hasCustomCover(coverCache)) {
                coverCache.getCustomCoverFile(current.id).inputStream().use {
                    coverCache.setCustomCoverToCache(target, it)
                }
                // RK: bump the timestamp so Coil reloads, matching the novel engine and every other
                // custom-cover write. Without it a target that already had a custom cover keeps
                // showing the old one, since the cache key does not change.
                updateManga.awaitUpdateCoverLastModified(target.id)
            }
            // RK: before the swap, so a failed write fails the row with the library untouched
            if (MigrationFlag.CUSTOM_INFO in flags) {
                carryCustomInfo.await(EntryId.Manga(current.id), EntryId.Manga(target.id))
            }

            val currentMangaUpdate = MangaUpdate(current.id) {
                favoriteAt = null
            }
                .takeIf { replace }
            val targetMangaUpdate = MangaUpdate(target.id) {
                favoriteAt = current.favoriteAt?.takeIf { replace } ?: Clock.System.now()
                chapterFlags = current.chapterFlags
                viewerFlags = current.viewerFlags
                // RK -->
                if (MigrationFlag.NOTES in flags && current.notes.isNotBlank()) notes = current.notes
                // RK <--
            }

            // RK --> the favorite swap and the merge-group rewrite are ONE unit of work, with the
            // swap genuinely last inside it. They used to be two transactions with a suspension point
            // between them, so a batch the user cancelled could commit the swap and never reach the
            // rewrite: the source ended up out of the library but still in the group, feeding
            // chapters into it while invisible there and unreachable to unmerge.
            swapEffects.swapping(EntryId.Manga(target.id), transactions) {
                // In the swap's transaction, so a failed swap takes the copied sheet back with it
                if (MigrationFlag.NOTES in flags) {
                    carryCharacterSheet.await(EntryId.Manga(current.id), EntryId.Manga(target.id))
                    carryTranslation.await(EntryId.Manga(current.id), EntryId.Manga(target.id))
                }
                hideSeries.keepAcrossSwap(EntryId.Manga(current.id), EntryId.Manga(target.id), replace) {
                    // The target takes the source's place in the group on a replace, or joins it on a
                    // copy. Works for manual and same-title auto groups.
                    if (replace) {
                        mangaMergeManager.replaceInGroup(current.id, target.id)
                    } else if (mergeGroup.size > 1) {
                        mangaMergeManager.merge(mergeGroup.toList() + target.id)
                    }
                    // Checked, where upstream discards the result. The swap is the step that decides which
                    // entry is in the library; letting it fail quietly reports the row as Migrated with
                    // the source still favorited. Throwing here rolls the group rewrite back with it.
                    check(updateManga.awaitAll(listOfNotNull(currentMangaUpdate, targetMangaUpdate))) {
                        "Migration favorite swap failed (${current.id} -> ${target.id})"
                    }
                }
            }
            swapEffects.afterSwap(
                EntryId.Manga(current.id),
                EntryId.Manga(target.id),
                replace,
                categoryIds,
                settingsOwner = mergeGroup.first(),
                carriedChapters = MigrationFlag.CHAPTER in flags,
            ) {
                if (MigrationFlag.REMOVE_DOWNLOAD in flags) {
                    downloadManager.deleteManga(current, sourceManager.getOrStub(current.source))
                }
            }
            // RK <--
        } catch (e: Throwable) {
            if (e is CancellationException) {
                throw e
            }
            // RK: rethrown after logging, where upstream swallowed. A caller that shows per-row
            // outcomes has to be able to tell a failure from a success; the ones that don't care
            // catch it themselves.
            logcat(LogPriority.ERROR, e) { "Manga migration failed" }
            throw e
        }
    }
}
