// Novel backup. Net-new Reikai file: the light-novel twin of MangaBackupCreator, pinned by
// backupEntries (BackupEntryDriverTest, GroupMemberBackupConformanceTest), the driver both run through,
// plus the novel categories and the merge groups (serialized from the merge_group tables as stable
// {url, source} refs so they survive restore). The entries and merge groups are gated on
// BackupOptions.includeNovels; the categories ride the Categories option alone, as manga's do.
package eu.kanade.tachiyomi.data.backup.create.creators

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupNovelCategory
import eu.kanade.tachiyomi.data.backup.models.BackupNovelChapter
import eu.kanade.tachiyomi.data.backup.models.BackupNovelHistory
import eu.kanade.tachiyomi.data.backup.models.BackupNovelMergeGroup
import eu.kanade.tachiyomi.data.backup.models.BackupNovelSource
import eu.kanade.tachiyomi.data.backup.models.BackupNovelSourceRef
import eu.kanade.tachiyomi.data.backup.models.BackupNovelTracking
import eu.kanade.tachiyomi.data.backup.models.toBackupReadingSession
import kotlinx.coroutines.flow.first
import mihon.core.common.extensions.toEpochMillisOrZero
import reikai.data.backup.BackupEntryParts
import reikai.data.backup.ChapterTombstoneBackupParts
import reikai.data.backup.ChunkRead
import reikai.data.backup.TranslationBackup
import reikai.data.backup.mergeGroupRefs
import reikai.data.backup.writeCategories
import reikai.data.backup.writeCharacters
import reikai.data.backup.writeCustomInfo
import reikai.data.backup.writeLocalVolumes
import reikai.data.backup.writeRows
import reikai.domain.category.CategoryContentType
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.ChapterNumberOverrideRepository
import reikai.domain.chapter.ChapterTombstoneRepository
import reikai.domain.chapter.LocalVolumeRepository
import reikai.domain.chapter.VolumePickRepository
import reikai.domain.chapter.toStoredValue
import reikai.domain.character.CharacterRepository
import reikai.domain.library.ContentType
import reikai.domain.library.LibraryHiddenRepository
import reikai.domain.library.LibraryManualOrderRepository
import reikai.domain.library.StoredType
import reikai.domain.merge.MergeGroupRepository
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelHistoryRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.NovelTrackRepository
import reikai.domain.novel.local.LocalNovelLanguageRepository
import reikai.domain.novel.model.CustomNovelInfo
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelTrack
import reikai.domain.novel.repository.CustomNovelInfoRepository
import reikai.domain.readinglog.ReadingLogRepository
import reikai.domain.readinglog.ReadingPaceRepository
import reikai.novel.local.LocalNovelSource
import reikai.novel.source.NovelSourceManager
import tachiyomi.domain.category.repository.CategoryRepository

@Inject
class NovelBackupCreator(
    private val novelRepository: NovelRepository,
    private val novelChapterRepository: NovelChapterRepository,
    private val categoryRepository: CategoryRepository,
    private val novelTrackRepository: NovelTrackRepository,
    private val mergeGroupRepository: MergeGroupRepository,
    private val customNovelInfoRepository: CustomNovelInfoRepository,
    private val novelHistoryRepository: NovelHistoryRepository,
    private val novelSourceManager: NovelSourceManager,
    private val chapterNumberOverrides: ChapterNumberOverrideRepository,
    private val copyMarks: ChapterCopyMarkRepository,
    private val localVolumes: LocalVolumeRepository,
    private val volumePicks: VolumePickRepository,
    private val readingLog: ReadingLogRepository,
    private val readingPace: ReadingPaceRepository,
    private val localNovelLanguages: LocalNovelLanguageRepository,
    private val manualOrder: LibraryManualOrderRepository,
    private val tombstones: ChapterTombstoneRepository,
    private val libraryHides: LibraryHiddenRepository,
    private val characters: CharacterRepository,
    private val translationBackup: TranslationBackup,
) : BackupEntryParts<Novel, BackupNovel> {

    // The chapters part reads the word counts and history the read-aloud times, from the same chunk-wide row.
    private val chunkPace = ChunkRead { readingPace.novelChapterPace(it) }

    private val keptStates =
        ChapterTombstoneBackupParts(StoredType.NOVELS, tombstones, Novel::id, BackupNovel::chapterTombstones)

    suspend fun novelCategories(options: BackupOptions): List<BackupNovelCategory> =
        if (options.categories) backupNovelCategories() else emptyList()

    // Written with the novels, as the manga groups are, so the caller gates both on Library entries.
    suspend fun novelMerges(): List<BackupNovelMergeGroup> = serializeGroups()

    /** Each source's name, as manga's source list carries it, so a restore can name one not installed. */
    suspend fun sources(sourceIds: Set<String>): List<BackupNovelSource> =
        sourceIds.map { BackupNovelSource(name = novelSourceManager.nameOf(it), sourceId = it) }

    // The option gates, the choice of which novels to back up and the chunking live in the driver shared
    // with manga (reikai.data.backup.backupEntries), so this class answers one part at a time for a whole
    // chunk.
    override suspend fun favorites(): List<Novel> = novelRepository.getFavorites()

    override fun identity(entry: Novel): Any = entry.id

    override suspend fun readNotInLibrary(): List<Novel> = novelRepository.getReadNovelsNotInLibrary()

    override suspend fun groupMembersOutsideLibrary(): List<Novel> =
        novelRepository.getByIds(mergeGroupRepository.getAllMemberships(ContentType.NOVELS).keys.toList())
            .filterNot { it.favorite }

    override suspend fun base(entries: List<Novel>): List<BackupNovel> {
        // Keyed by series path alone, so only a local novel reads it.
        val languages = localNovelLanguages.getAll()
        val excluded = novelChapterRepository.getExcludedScanlatorsByNovelIds(entries.map { it.id })
        val hiddenIds = libraryHides.subscribe(StoredType.NOVELS).first()
        val backups = entries.map { novel ->
            novel.toBackupNovel().apply {
                if (LocalNovelSource.isLocal(novel.source)) language = languages[novel.url]
                libraryHidden = novel.id in hiddenIds
                excludedScanlators = excluded[novel.id].orEmpty()
            }
        }
        // A local series' grouping describes the series, not its chapters, so it rides with every entry.
        val isLocal = { novel: Novel -> LocalNovelSource.isLocal(novel.source) }
        val batch = entries.zip(backups)
        batch.writeLocalVolumes(StoredType.NOVELS, localVolumes, volumePicks, isLocal, Novel::id, Novel::url)
        batch.writeCharacters(StoredType.NOVELS, characters, Novel::id)
        translationBackup.write(batch, StoredType.NOVELS, Novel::id)
        return backups
    }

    override suspend fun chapters(batch: List<Pair<Novel, BackupNovel>>) {
        val novelIds = batch.map { it.first.id }
        val overridesByNovelId = chapterNumberOverrides.getByOwners(StoredType.NOVELS, novelIds)
        val marksByNovelId = copyMarks.loadedMarks(StoredType.NOVELS)
        val wordsByChapterId = chunkPace(novelIds).associate { it.chapterId to it.words }
        batch.writeRows(novelChapterRepository.getByNovelIds(novelIds), Novel::id) { entry, backup, chapters ->
            val overrides = overridesByNovelId[entry.id].orEmpty()
            val marks = marksByNovelId[entry.id].orEmpty()
            backup.chapters = chapters.map {
                it.toBackupNovelChapter(
                    sourceNumber = overrides[it.url]?.sourceNumber,
                    words = wordsByChapterId[it.id],
                    copyMark = marks[it.url]?.toStoredValue(),
                )
            }
        }
        keptStates.chapters(batch)
    }

    override suspend fun categories(batch: List<Pair<Novel, BackupNovel>>) {
        val categoriesByNovelId = categoryRepository.getCategoriesByNovelIds(batch.map { it.first.id })
        batch.writeCategories(ContentType.NOVELS, Novel::id, categoriesByNovelId, {
            categories = it
        }, manualOrder, categoryRepository)
    }

    override suspend fun tracking(batch: List<Pair<Novel, BackupNovel>>) {
        val tracksByNovelId = novelTrackRepository.getTracksByNovelIds(batch.map { it.first.id })
        batch.writeRows(tracksByNovelId, Novel::id) { _, backup, tracks ->
            backup.tracking = tracks.map { it.toBackupNovelTracking() }
        }
    }

    override suspend fun history(batch: List<Pair<Novel, BackupNovel>>) {
        val novelIds = batch.map { it.first.id }
        val historyByNovelId = novelHistoryRepository.getUrlKeyedHistoryByNovelIds(novelIds)
        val sessionsByNovelId = readingLog.sessionsByUrl(ContentType.NOVELS, novelIds)
        val listenedByNovelId = chunkPace(novelIds)
            .groupBy({ it.novelId }, { it.url to it.listenedMs })
            .mapValues { (_, listened) -> listened.toMap() }
        batch.forEach { (entry, backup) ->
            val listened = listenedByNovelId[entry.id].orEmpty()
            val history = historyByNovelId[entry.id].orEmpty().map {
                BackupNovelHistory(
                    url = it.chapterUrl,
                    lastRead = it.readAt.toEpochMillisOrZero(),
                    readDuration = it.readDuration,
                    listenedMs = listened[it.chapterUrl] ?: 0,
                )
            }
            if (history.isNotEmpty()) {
                backup.history = history
            }
            // Sessions ride the history option, keyed by url as history is, as for manga.
            backup.readingSessions = sessionsByNovelId[entry.id].orEmpty().map { it.toBackupReadingSession() }
        }
        keptStates.history(batch)
    }

    override suspend fun customInfo(batch: List<Pair<Novel, BackupNovel>>) {
        batch.writeCustomInfo(customNovelInfoRepository.getAllAsFlow().first(), CustomNovelInfo::novelId, Novel::id)
    }

    private suspend fun backupNovelCategories(): List<BackupNovelCategory> {
        val manualBases = manualOrder.subscribeBases().first()
        // Skip the shared universal row 0 (the uncategorized sentinel), like the manga category backup.
        return categoryRepository.getAll(CategoryContentType.NOVEL)
            .filterNot { it.isSystemCategory }
            .map {
                BackupNovelCategory(
                    name = it.name,
                    order = it.order,
                    id = it.id,
                    flags = it.flags,
                    manualBase = manualBases[it.id],
                )
            }
    }

    /** The persisted novel merge groups as {url, source} refs, read from the merge_group tables. */
    private suspend fun serializeGroups(): List<BackupNovelMergeGroup> =
        mergeGroupRefs(mergeGroupRepository.getAllMemberships(ContentType.NOVELS)) { id ->
            novelRepository.getById(id)?.let { BackupNovelSourceRef(url = it.url, source = it.source) }
        }.map { BackupNovelMergeGroup(refs = it) }
}

internal fun Novel.toBackupNovel() = BackupNovel(
    source = this.source,
    url = this.url,
    title = this.title,
    artist = this.artist,
    author = this.author,
    description = this.description,
    genre = this.genre.orEmpty(),
    status = this.status,
    thumbnailUrl = this.thumbnailUrl,
    dateAdded = this.favoriteAt.toEpochMillisOrZero(),
    lastUpdate = this.lastUpdate.toEpochMillisOrZero(),
    initialized = this.initialized,
    chapterFlags = this.chapterFlags,
    updateStrategy = this.updateStrategy,
    coverLastModified = this.coverLastModified.toEpochMillisOrZero(),
    totalPages = this.totalPages,
    favorite = this.favorite,
    notes = this.notes,
    viewerFlags = this.viewerFlags,
    nextUpdate = this.nextUpdate.toEpochMillisOrZero(),
)

internal fun NovelChapter.toBackupNovelChapter(sourceNumber: Double?, words: Long?, copyMark: Long?) =
    BackupNovelChapter(
        url = this.url,
        name = this.name,
        read = this.read,
        bookmark = this.bookmark,
        lastTextProgress = this.lastTextProgress,
        chapterNumber = this.chapterNumber,
        sourceOrder = this.sourceOrder,
        dateFetch = this.dateFetch.toEpochMilliseconds(),
        dateUpload = this.dateUpload.toEpochMillisOrZero(),
        page = this.page,
        scanlator = this.scanlator,
        scanlators = this.scanlators,
        sourceChapterNumber = sourceNumber,
        words = words ?: 0,
        copyMark = copyMark,
    )

private fun NovelTrack.toBackupNovelTracking() = BackupNovelTracking(
    trackerId = this.trackerId,
    remoteId = this.remoteId,
    libraryId = this.libraryId,
    title = this.title,
    lastChapterRead = this.lastChapterRead,
    totalChapters = this.totalChapters,
    status = this.status,
    score = this.score,
    remoteUrl = this.remoteUrl,
    startDate = this.startDate.toEpochMillisOrZero(),
    finishDate = this.finishDate.toEpochMillisOrZero(),
    private = this.private,
)
