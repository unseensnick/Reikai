// Novel backup. Net-new Reikai file: the light-novel twin of MangaRestorer. Matches
// or inserts each novel by url+source, re-links its chapters (by url), categories (by name), tracks
// (by tracker id) and history (chapter url -> new chapter id), then materializes the merge groups into
// the merge_group tables from the backup's {url, source} refs once every novel has its fresh id.
// The two share their merge rules (RestoreMergeRules.kt), pinned by RestoreMergeConformanceTest.
package eu.kanade.tachiyomi.data.backup.restore.restorers

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.backup.models.BackupCustomInfo
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupNovelCategory
import eu.kanade.tachiyomi.data.backup.models.BackupNovelHistory
import eu.kanade.tachiyomi.data.backup.models.BackupNovelMergeGroup
import eu.kanade.tachiyomi.data.backup.models.BackupNovelSourceRef
import eu.kanade.tachiyomi.data.backup.models.BackupNovelTracking
import eu.kanade.tachiyomi.data.backup.models.customInfo
import eu.kanade.tachiyomi.data.backup.models.evidence
import eu.kanade.tachiyomi.data.backup.models.legacyEdits
import eu.kanade.tachiyomi.data.backup.models.toUrlReadingSession
import kotlinx.datetime.TimeZoneContext
import kotlinx.datetime.toLocalDateTime
import mihon.core.common.extensions.toInstantOrNull
import reikai.data.backup.BackedUpManualBase
import reikai.data.backup.ReleaseBackupStore
import reikai.data.backup.TranslationBackup
import reikai.data.backup.backedUpByOrder
import reikai.data.backup.backupCategoryIds
import reikai.data.backup.restoreBases
import reikai.data.backup.restoreCharacters
import reikai.data.backup.restoreLocalVolumes
import reikai.data.backup.restoreReleases
import reikai.data.backup.restoredManualOrder
import reikai.data.backup.retainNovel
import reikai.data.novel.novelFetchInterval
import reikai.domain.backup.ReleaseInput
import reikai.domain.backup.RestoredChapterState
import reikai.domain.backup.backupChapterReadAhead
import reikai.domain.backup.backupDetailsWin
import reikai.domain.backup.deviceKeepsPlacement
import reikai.domain.backup.foldBackup
import reikai.domain.backup.foldChapterCopies
import reikai.domain.backup.foldHistoryCopies
import reikai.domain.backup.restoredFavoriteAt
import reikai.domain.backup.restoredHistoryValues
import reikai.domain.backup.restoredNextUpdate
import reikai.domain.category.BackedUpCategory
import reikai.domain.category.CategoryContentType
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.ChapterNumberOverrideRepository
import reikai.domain.chapter.ChapterTombstoneRepository
import reikai.domain.chapter.LocalVolumeRepository
import reikai.domain.chapter.VolumePickRepository
import reikai.domain.character.CharacterRepository
import reikai.domain.entry.EntryId
import reikai.domain.entry.toCustomNovelInfo
import reikai.domain.library.ContentType
import reikai.domain.library.LibraryManualOrderRepository
import reikai.domain.library.ManualOrderPosition
import reikai.domain.library.ReleaseInterval
import reikai.domain.library.StoredType
import reikai.domain.library.novelCategoryFlagsToMangaLayout
import reikai.domain.merge.PrefEraGrouping
import reikai.domain.merge.RestoreMergeGroups
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelHistoryRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.NovelTrackRepository
import reikai.domain.novel.interactor.SetCustomNovelInfo
import reikai.domain.novel.local.LocalNovelLanguageRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.reader.ChapterProgress
import reikai.domain.readinglog.ReadingLogRepository
import reikai.domain.readinglog.ReadingPaceRepository
import reikai.novel.local.LocalNovelSource
import reikai.translate.TranslatedSeries
import tachiyomi.domain.category.model.NewCategory
import tachiyomi.domain.category.repository.CategoryRepository
import kotlin.time.Clock

@Inject
class NovelRestorer(
    private val releases: ReleaseBackupStore,
    private val novelRepository: NovelRepository,
    private val novelChapterRepository: NovelChapterRepository,
    private val manualOrder: LibraryManualOrderRepository,
    private val categoryRepository: CategoryRepository,
    private val novelTrackRepository: NovelTrackRepository,
    private val restoreMergeGroups: RestoreMergeGroups,
    private val setCustomNovelInfo: SetCustomNovelInfo,
    private val novelHistoryRepository: NovelHistoryRepository,
    private val chapterNumberOverrides: ChapterNumberOverrideRepository,
    private val copyMarks: ChapterCopyMarkRepository,
    private val localVolumes: LocalVolumeRepository,
    private val volumePicks: VolumePickRepository,
    private val readingLog: ReadingLogRepository,
    private val readingPace: ReadingPaceRepository,
    private val localNovelLanguages: LocalNovelLanguageRepository,
    private val tombstones: ChapterTombstoneRepository,
    private val characters: CharacterRepository,
    private val translationBackup: TranslationBackup,
) {

    private val timeZone = TimeZoneContext.System.currentTimeZone()
    private val now = Clock.System.now().toLocalDateTime(timeZone)
    private val currentFetchWindow = ReleaseInterval.window(now.date)

    /**
     * Create any novel categories the backup has that the device doesn't, matched by name. A backup without
     * [sortOverridesStored] predates the fold into the shared table, whose novel flags swap Downloaded and Tracker
     * score, so they are read in that layout ([novelCategoryFlagsToMangaLayout]).
     */
    suspend fun restoreCategories(backupCategories: List<BackupNovelCategory>, sortOverridesStored: Boolean) {
        if (backupCategories.isEmpty()) return
        val created = newCategories(backupCategories).sortedBy { it.order }
        // The database places each after every row of either library, and all of them or none land.
        categoryRepository.insertAll(
            created.map {
                val flags = if (sortOverridesStored) it.flags else novelCategoryFlagsToMangaLayout(it.flags)
                NewCategory(name = it.name, flags = flags, contentType = CategoryContentType.NOVEL)
            },
        )
        manualOrder.restoreBases(
            created.mapNotNull { backup ->
                backup.manualBase?.let { BackedUpManualBase(backup.name, CategoryContentType.NOVEL, it) }
            },
        ) { categoryRepository.getAll(CategoryContentType.NOVEL) }
    }

    /** The novels in this device's library, whose categories a restore keeping them leaves alone. */
    suspend fun libraryIds(): Set<Long> = novelRepository.getFavorites().mapTo(HashSet()) { it.id }

    /** The backup's novel categories this device has no row for, which a restore adds, as the Restore screen counts. */
    suspend fun newCategories(backupCategories: List<BackupNovelCategory>): List<BackupNovelCategory> {
        val dbCategoryNames = categoryRepository.getAll(CategoryContentType.NOVEL).mapTo(HashSet()) { it.name }
        return backupCategories.filter { it.name !in dbCategoryNames }
    }

    /** [universalOrders] are the backup's universal categories, which only its manga list records as such. */
    suspend fun restore(
        backupNovel: BackupNovel,
        backupCategories: List<BackupNovelCategory>,
        keepLibraryCategories: Boolean = false,
        universalOrders: Set<Long> = emptySet(),
        reportConflicts: (Int) -> Unit = {},
        chapterLinks: (source: String, links: Map<String, String>) -> Unit = { _, _ -> },
    ) {
        val dbNovel = novelRepository.getByUrlAndSource(backupNovel.url, backupNovel.source)
        val novel = backupNovel.toNovelImpl()

        val restored = if (dbNovel == null) {
            novel.copy(id = checkNotNull(novelRepository.insert(novel)) { "Failed to insert novel ${novel.url}" })
        } else {
            mergeNovel(novel, dbNovel).also {
                check(novelRepository.update(it)) { "Failed to update novel ${novel.url}" }
            }
        }
        val novelId = restored.id

        val encoded = backupNovel.chapters + backupNovel.separateChapters
        val decoded = encoded.map { it.toChapterImpl(novelId) }
        val inputs = decoded.mapIndexed { index, chapter ->
            ReleaseInput(
                chapter.url,
                encoded[index].evidence(index >= backupNovel.chapters.size),
                RestoredChapterState(chapter.read, chapter.bookmark, chapter.lastTextProgress),
                chapter.chapterNumber,
                encoded[index].words,
                chapter.name,
                groups = chapter.scanlators,
            )
        }
        val lastRead = backupNovel.lastReadAt?.toInstantOrNull()?.takeIf {
            backupNovel.releaseActivity.isEmpty() && backupNovel.history.isEmpty()
        }
        val chapters = if (lastRead == null && inputs.isEmpty() && backupNovel.releaseActivity.isEmpty() &&
            backupNovel.history.isEmpty() && backupNovel.readingSessions.isEmpty() &&
            backupNovel.chapterTombstones.isEmpty()
        ) {
            novelChapterRepository.getByNovelId(novelId)
        } else {
            releases.restoreReleases(
                StoredType.NOVELS,
                novelId,
                translationBackup.checkAddresses(
                    TranslatedSeries.novel(novelId, restored.source, restored.url),
                    inputs,
                ),
                backupNovel.releaseActivity,
                reportConflicts,
                removed = backupNovel.chapterTombstones.map { it.toChapterTombstone(ChapterProgress.Percent.FULL) },
                chapterLinks = { chapterLinks(restored.source, it) },
                titleUrl = restored.url,
                insertRetained = { index, at -> releases.retainNovel(decoded[index], at) },
            ) { selection ->
                val numbers = selection.returningNumbers(
                    StoredType.NOVELS,
                    novelId,
                    inputs,
                    chapterNumberOverrides,
                )
                val active = selection.active.map { (index, url) ->
                    val chapter = decoded[index]
                    chapter.copy(
                        url = url,
                        chapterNumber = numbers[index] ?: chapter.chapterNumber,
                        rawChapterNumber = inputs[index].info.rawNumber?.takeIf { it.isFinite() },
                    )
                }
                val restoredChapters = restoreChapters(novelId, active)
                val byUrl = restoredChapters.associate { it.url to it.id }
                selection.active.forEach { (index, url) ->
                    val words = inputs[index].words
                    if (words > 0) readingPace.keepLength(byUrl.getValue(url), words)
                }
                selection.restoreEdits(StoredType.NOVELS, novelId, inputs, chapterNumberOverrides, copyMarks)
                val history = backupNovel.history.mapNotNull { row ->
                    val url = selection.activityAddress(row.url) ?: return@mapNotNull null
                    if (url == row.url) row else BackupNovelHistory(url, row.lastRead, row.readDuration, row.listenedMs)
                }
                restoreHistory(novelId, restoredChapters, history)
                readingLog.restore(
                    ContentType.NOVELS,
                    novelId,
                    backupNovel.readingSessions.mapNotNull { session ->
                        val url = selection.activityAddress(session.url) ?: return@mapNotNull null
                        val restoredSession = session.toUrlReadingSession()
                        if (url == session.url) restoredSession else restoredSession.copy(chapterUrl = url)
                    },
                )
                tombstones.restore(
                    StoredType.NOVELS,
                    novelId,
                    selection.tombstones,
                    active.map { it.url }.filter(selection::safe),
                )
                // A legacy title stamp cannot identify one of two releases at the same address.
                if (lastRead != null && selection.canSeedHistory()) {
                    novelHistoryRepository.seedLastRead(novelId, lastRead)
                }
                restoredChapters
            }
        }
        // As on manga, add exclusions without clearing any the device already has.
        if (backupNovel.excludedScanlators.isNotEmpty()) {
            novelChapterRepository.addExcludedScanlators(novelId, backupNovel.excludedScanlators.toSet())
        }
        backupNovel.restoreLocalVolumes(StoredType.NOVELS, localVolumes, volumePicks, backupNovel.url)
        backupNovel.restoreCharacters(StoredType.NOVELS, characters, novelId)
        translationBackup.restore(backupNovel, TranslatedSeries.novel(novelId, restored.source, restored.url))
        // Predicted from the restored chapters, keeping a next update still ahead, as manga's restore does.
        novelRepository.getById(novelId)?.let { stored ->
            val update = novelFetchInterval(
                stored,
                { novelChapterRepository.getByNovelId(novelId, applyScanlatorFilter = true) },
                currentFetchWindow,
                timeZone,
                now,
            ).apply {
                nextUpdate = restoredNextUpdate(restored.nextUpdate, nextUpdate, currentFetchWindow)
            }
            check(novelRepository.update(update)) { "Failed to update novel ${novel.url}" }
        }
        if (!deviceKeepsPlacement(
                keepLibraryCategories,
                dbNovel?.favorite,
            )
        ) {
            restoreCategoryPlaces(novelId, backupNovel, backupCategories.backedUpByOrder(universalOrders))
        }
        restoreTracks(novelId, backupNovel.tracking)
        // An entry without custom info leaves the device's own alone, as manga does, pinned by
        // BackupCustomInfoConformanceTest.
        (backupNovel.customInfo ?: backupNovel.legacyEdits())?.let { restoreCustomInfo(novelId, it) }
        // Only where the device has read none: its files name the language now, as a local manga's memo
        // keeps the device's. A backup made before the language was carried leaves it alone too.
        if (LocalNovelSource.isLocal(backupNovel.source) && localNovelLanguages.get(backupNovel.url) == null) {
            backupNovel.language?.let { localNovelLanguages.set(backupNovel.url, it) }
        }
    }

    /**
     * The device's row with the backup folded in by the rules manga's restore shares. User edits are not
     * in the row (they live in the custom_novel_info overlay, restored from the entry's custom fields).
     */
    private fun mergeNovel(novel: Novel, dbNovel: Novel): Novel {
        val details = if (backupDetailsWin(dbNovel.initialized, novel.initialized)) novel else dbNovel
        return dbNovel.copy(
            favoriteAt = restoredFavoriteAt(dbNovel.favoriteAt, novel.favoriteAt),
            title = details.title,
            author = details.author,
            artist = details.artist,
            description = details.description,
            genre = details.genre,
            status = details.status,
            thumbnailUrl = details.thumbnailUrl,
            updateStrategy = details.updateStrategy,
            totalPages = details.totalPages,
            initialized = dbNovel.initialized || novel.initialized,
            nextUpdate = dbNovel.nextUpdate ?: novel.nextUpdate,
            details = details.details.over(if (details === novel) dbNovel.details else novel.details),
        )
    }

    /** The novel's chapters as stored once the backup's are in, so the steps after this read no list. */
    private suspend fun restoreChapters(
        novelId: Long,
        backupChapters: List<NovelChapter>,
    ): List<NovelChapter> {
        val dbChapters = novelChapterRepository.getByNovelId(novelId)
        val dbChaptersByUrl = dbChapters.associateBy { it.url }
        val inserted = mutableListOf<NovelChapter>()
        backupChapters.foldChapterCopies(
            url = { it.url },
            state = { RestoredChapterState(it.read, it.bookmark, it.lastTextProgress) },
            withState = { kept, state ->
                kept.copy(read = state.read, bookmark = state.bookmark, lastTextProgress = state.progress)
            },
        ).forEach { incoming ->
            val dbChapter = dbChaptersByUrl[incoming.url]
            if (dbChapter == null) {
                val id = checkNotNull(novelChapterRepository.insert(incoming)) {
                    "Failed to insert chapter ${incoming.url}"
                }
                inserted += incoming.copy(id = id)
            } else {
                // Keep the device's structural fields; only fold in read state from the backup.
                val readState = RestoredChapterState(dbChapter.read, dbChapter.bookmark, dbChapter.lastTextProgress)
                    .foldBackup(RestoredChapterState(incoming.read, incoming.bookmark, incoming.lastTextProgress))
                val merged = dbChapter.copy(
                    read = readState.read,
                    bookmark = readState.bookmark,
                    lastTextProgress = readState.progress,
                )
                if (merged != dbChapter) {
                    check(novelChapterRepository.update(merged)) { "Failed to update chapter ${merged.url}" }
                }
            }
        }
        return dbChapters + inserted
    }

    /** The novel's categories and its places in their Manual orders, both naming categories by backup order. */
    private suspend fun restoreCategoryPlaces(
        novelId: Long,
        backupNovel: BackupNovel,
        backupCategories: Map<Long, BackedUpCategory>,
    ) {
        if (backupNovel.categories.isEmpty() && backupNovel.manualOrder.isEmpty()) return
        val categoryIdOf = backupCategoryIds(backupCategories, categoryRepository.getAll(CategoryContentType.NOVEL))
        val categoryIds = backupNovel.categories.mapNotNull(categoryIdOf)
        if (categoryIds.isNotEmpty()) {
            novelRepository.setCategories(novelId, categoryIds)
        }
        val places = backupNovel.restoredManualOrder(categoryIdOf)
        if (places.isNotEmpty()) {
            manualOrder.upsert(
                places.map { (categoryId, position) ->
                    ManualOrderPosition(ContentType.NOVELS, novelId, categoryId, position)
                },
            )
        }
    }

    private suspend fun restoreTracks(
        novelId: Long,
        backupTracks: List<BackupNovelTracking>,
    ) {
        if (backupTracks.isEmpty()) return
        // The upsert updates the stored row in place, keeping its id, so it serves both cases.
        val dbTracksByTracker = novelTrackRepository.getTracksByNovelId(novelId).associateBy { it.trackerId }
        backupTracks.forEach { backupTrack ->
            val incoming = backupTrack.toTrackImpl(novelId, timeZone)
            val dbTrack = dbTracksByTracker[incoming.trackerId]
            val toUpsert = if (dbTrack == null) {
                incoming
            } else {
                val lastChapterRead = backupChapterReadAhead(dbTrack.lastChapterRead, incoming.lastChapterRead)
                    ?: return@forEach
                dbTrack.copy(lastChapterRead = lastChapterRead)
            }
            check(novelTrackRepository.upsert(toUpsert)) { "Failed to upsert track ${toUpsert.trackerId}" }
        }
    }

    private suspend fun restoreHistory(
        novelId: Long,
        chapters: List<NovelChapter>,
        backupHistory: List<BackupNovelHistory>,
    ) {
        val chapterIdsByUrl = chapters.associate { it.url to it.id }
        val storedByChapter = if (backupHistory.isEmpty()) {
            emptyMap()
        } else {
            novelHistoryRepository.getHistoryByNovelId(novelId).associateBy { it.chapterId }
        }
        backupHistory
            .map { it.toRestoredHistory() }
            .foldHistoryCopies()
            .forEach { history ->
                val chapterId = chapterIdsByUrl[history.chapterUrl] ?: return@forEach
                val device = storedByChapter[chapterId]
                val (readAt, duration) = restoredHistoryValues(history, device?.readAt, device?.readDuration ?: 0L)
                novelHistoryRepository.restoreHistory(chapterId, readAt, duration)
            }
        // Copies of one chapter are one chapter's listening, as their read time is.
        backupHistory.groupBy { it.url }.forEach { (url, copies) ->
            val listened = copies.sumOf { it.listenedMs }
            val chapterId = chapterIdsByUrl[url] ?: return@forEach
            if (listened > 0) readingPace.keepListenedTime(chapterId, listened)
        }
    }

    /**
     * Materialize the backup's novel merge groups into the merge_group tables. Each ref is resolved to
     * the restored novel's fresh id; the shared [RestoreMergeGroups] decides the rest, so both content
     * types restore grouping the same way.
     */
    suspend fun restoreMerges(
        merges: List<BackupNovelMergeGroup>,
        prefEra: PrefEraGrouping<BackupNovelSourceRef>?,
    ) {
        restoreMergeGroups.fromBackup(ContentType.NOVELS, merges.map { it.refs }, prefEra) {
            restoredId(it.source, it.url)
        }
    }

    /** The restored row a backup ref names, for the steps that run once every entry is back. */
    suspend fun restoredId(source: String, url: String): Long? = novelRepository.getByUrlAndSource(url, source)?.id

    /** An older root-list row for a novel the backup does not list, applied when the device has it. */
    suspend fun restoreCustomInfo(source: String, url: String, info: BackupCustomInfo) {
        novelRepository.getByUrlAndSource(url, source)?.let { restoreCustomInfo(it.id, info) }
    }

    private suspend fun restoreCustomInfo(novelId: Long, info: BackupCustomInfo) {
        setCustomNovelInfo.restore(info.toCustomNovelInfo(novelId))
    }
}
