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
import eu.kanade.tachiyomi.data.backup.models.putDetails
import kotlinx.coroutines.flow.first
import kotlinx.datetime.TimeZone
import kotlinx.datetime.TimeZoneContext
import mihon.core.common.extensions.toEpochMillisOrZero
import reikai.data.backup.BackupEntryParts
import reikai.data.backup.ChapterBackupParts
import reikai.data.backup.ReleaseBackupStore
import reikai.data.backup.TranslationBackup
import reikai.data.backup.mergeGroupRefs
import reikai.data.backup.writeCategories
import reikai.data.backup.writeCharacters
import reikai.data.backup.writeCustomInfo
import reikai.data.backup.writeLocalVolumes
import reikai.data.backup.writeReleases
import reikai.data.backup.writeRows
import reikai.domain.category.CategoryContentType
import reikai.domain.chapter.ChapterTombstoneRepository
import reikai.domain.chapter.LocalVolumeRepository
import reikai.domain.chapter.VolumePickRepository
import reikai.domain.character.CharacterRepository
import reikai.domain.library.ContentType
import reikai.domain.library.LibraryHiddenRepository
import reikai.domain.library.LibraryManualOrderRepository
import reikai.domain.library.StoredType
import reikai.domain.merge.MergeGroupRepository
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.NovelTrackRepository
import reikai.domain.novel.local.LocalNovelLanguageRepository
import reikai.domain.novel.model.CustomNovelInfo
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelTrack
import reikai.domain.novel.repository.CustomNovelInfoRepository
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
    releases: ReleaseBackupStore,
    private val novelSourceManager: NovelSourceManager,
    private val localVolumes: LocalVolumeRepository,
    private val volumePicks: VolumePickRepository,
    private val readingPace: ReadingPaceRepository,
    private val localNovelLanguages: LocalNovelLanguageRepository,
    private val manualOrder: LibraryManualOrderRepository,
    tombstones: ChapterTombstoneRepository,
    private val libraryHides: LibraryHiddenRepository,
    private val characters: CharacterRepository,
    private val translationBackup: TranslationBackup,
) : BackupEntryParts<Novel, BackupNovel> {

    private val chapterParts = ChapterBackupParts(
        StoredType.NOVELS,
        Novel::id,
        releases,
        tombstones,
        BackupNovel::chapterTombstones,
    ) { row, lastRead, duration ->
        BackupNovelHistory(row.url, lastRead, duration, row.listened)
    }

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

    override suspend fun chapters(batch: List<Pair<Novel, BackupNovel>>, withHistory: Boolean) {
        chapterParts.chapters(batch, withHistory) { novelIds, byOwner, placeholders ->
            val words = readingPace.novelChapterPace(novelIds).associate { it.chapterId to it.words }
            batch.writeRows(novelChapterRepository.getForBackup(novelIds), Novel::id) { entry, backup, chapters ->
                backup.writeReleases(chapters, byOwner.getValue(entry.id), NovelChapter::id, placeholders) {
                    it.toBackupNovelChapter(words = words[it.id])
                }
            }
        }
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
            backup.tracking = tracks.map { it.toBackupNovelTracking(TimeZoneContext.System.currentTimeZone()) }
        }
    }

    override suspend fun history(batch: List<Pair<Novel, BackupNovel>>) {
        chapterParts.history(batch)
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
).also { it.putDetails(details) }

internal fun NovelChapter.toBackupNovelChapter(words: Long? = null) =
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
        words = words ?: 0,
    ).also { it.putDetails(details) }

private fun NovelTrack.toBackupNovelTracking(timeZone: TimeZone) = BackupNovelTracking(
    trackerId = this.trackerId,
    remoteId = this.remoteId,
    libraryId = this.libraryId,
    title = this.title,
    lastChapterRead = this.lastChapterRead,
    totalChapters = this.totalChapters,
    status = this.status,
    score = this.score,
    remoteUrl = this.remoteUrl,
    startDate = this.startDate?.toInstant(timeZone).toEpochMillisOrZero(),
    finishDate = this.finishDate?.toInstant(timeZone).toEpochMillisOrZero(),
    startedOn = this.startDate,
    finishedOn = this.finishDate,
    private = this.private,
)
