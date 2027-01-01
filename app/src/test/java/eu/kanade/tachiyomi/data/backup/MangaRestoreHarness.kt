package eu.kanade.tachiyomi.data.backup

import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.NovelRestorer
import io.mockk.mockk
import reikai.data.backup.ReleaseBackupStore
import reikai.data.backup.TranslationBackup
import reikai.data.chapter.ChapterNumberOverrideRepositoryImpl
import reikai.data.chapter.ChapterTombstoneRepositoryImpl
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.novel.NovelHistoryRepositoryImpl
import reikai.data.novel.NovelRepositoryImpl
import reikai.data.novel.NovelTrackRepositoryImpl
import reikai.data.readinglog.ReadingLogRepositoryImpl
import reikai.data.readinglog.ReadingPaceRepositoryImpl
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.LocalVolumeRepository
import reikai.domain.chapter.NoChapterNumberOverrides
import reikai.domain.chapter.NoChapterTombstoneRepository
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.chapter.NoVolumePicks
import reikai.domain.chapter.VolumePickRepository
import reikai.domain.character.CharacterRepository
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.db.PassThroughTransactions
import reikai.domain.library.FakeLibraryManualOrderRepository
import reikai.domain.library.LibraryManualOrderRepository
import reikai.domain.merge.MergeGroupRepository
import reikai.domain.merge.RestoreMergeGroups
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.local.NoLocalNovelLanguages
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelTrack
import reikai.domain.readinglog.NoReadingLog
import reikai.domain.readinglog.NoReadingPace
import reikai.domain.readinglog.ReadingLogRepository
import reikai.domain.translate.noTranslationBackup
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.backup.RestoreRepositoryImpl
import tachiyomi.data.category.CategoryRepositoryImpl
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.manga.CustomMangaInfoRepositoryImpl
import tachiyomi.data.manga.MangaMetadataRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.data.track.TrackRepositoryImpl
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.interactor.GetMangaByUrlAndSourceId
import tachiyomi.domain.manga.interactor.SetCustomMangaInfo
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.CustomMangaInfoRepository
import tachiyomi.domain.track.model.Track

/** [MangaRestorer] with every repository production gives it, over [database]. */
fun mangaRestorer(
    database: Database,
    mergeGroups: MergeGroupRepository = mockk(relaxed = true),
    customInfo: CustomMangaInfoRepository = CustomMangaInfoRepositoryImpl(database),
    readingLog: ReadingLogRepository = NoReadingLog,
    localVolumes: LocalVolumeRepository = NoLocalVolumes,
    volumePicks: VolumePickRepository = NoVolumePicks,
    copyMarks: ChapterCopyMarkRepository = InMemoryChapterCopyMarks(),
    characters: CharacterRepository = FakeCharacterRepository(),
    translationBackup: TranslationBackup = noTranslationBackup(),
    manualOrder: LibraryManualOrderRepository = FakeLibraryManualOrderRepository(),
): MangaRestorer {
    val mangas = MangaRepositoryImpl(database)
    val chapters = ChapterRepositoryImpl(database)
    return MangaRestorer(
        restoreRepository = RestoreRepositoryImpl(
            tombstones = ChapterTombstoneRepositoryImpl(database),
            manualOrder = manualOrder,
            database = database,
            mangaRepository = mangas,
            chapterRepository = chapters,
            trackRepository = TrackRepositoryImpl(database),
            mangaMetadataRepository = MangaMetadataRepositoryImpl(database),
            setCustomMangaInfo = SetCustomMangaInfo(customInfo),
            chapterNumberOverrides = ChapterNumberOverrideRepositoryImpl(database),
            copyMarks = copyMarks,
            readingLog = readingLog,
        ),
        getCategories = GetCategories(CategoryRepositoryImpl(database)),
        fetchInterval = FetchInterval(GetChaptersByMangaId(chapters)),
        getMangaByUrlAndSourceId = GetMangaByUrlAndSourceId(mangas),
        restoreMergeGroups = RestoreMergeGroups(
            mergeGroups,
            PassThroughTransactions,
            mockk(relaxed = true),
            mockk(relaxed = true),
        ),
        setCustomMangaInfo = SetCustomMangaInfo(customInfo),
        localVolumes = localVolumes,
        volumePicks = volumePicks,
        getFavorites = GetFavorites(mangas),
        characters = characters,
        translationBackup = translationBackup,
    )
}

/**
 * The manga restore over a real in-memory database, from [MangaRestorer] down through the restore
 * repository, with every repository production uses. The restore rules live in the repository since
 * mihon 306befb21, so a test that mocks the queries no longer reaches them.
 */
class MangaRestoreHarness private constructor(val driver: JdbcSqliteDriver, val database: Database) : AutoCloseable {

    val mangas = MangaRepositoryImpl(database)
    val chapters = ChapterRepositoryImpl(database)
    val tracks = TrackRepositoryImpl(database)
    val categories = CategoryRepositoryImpl(database)
    val metadata = MangaMetadataRepositoryImpl(database)
    val customInfo = CustomMangaInfoRepositoryImpl(database)

    fun restorer(
        mergeGroups: MergeGroupRepository = mockk(relaxed = true),
        customInfo: CustomMangaInfoRepository = this.customInfo,
    ) = mangaRestorer(database, mergeGroups, customInfo)

    /** The novel restore over this database's categories, the rest of it relaxed. */
    fun novelCategoryRestorer(
        manualOrder: LibraryManualOrderRepository = FakeLibraryManualOrderRepository(),
        novels: NovelRepository = mockk(relaxed = true),
    ) = NovelRestorer(
        tombstones = NoChapterTombstoneRepository,
        characters = FakeCharacterRepository(),
        translationBackup = noTranslationBackup(),
        manualOrder = manualOrder,
        novelRepository = novels,
        novelChapterRepository = mockk(relaxed = true),
        categoryRepository = categories,
        novelTrackRepository = mockk(relaxed = true),
        restoreMergeGroups = RestoreMergeGroups(
            mockk(relaxed = true),
            PassThroughTransactions,
            mockk(relaxed = true),
            mockk(relaxed = true),
        ),
        setCustomNovelInfo = mockk(relaxed = true),
        releases = ReleaseBackupStore(database),
        novelHistoryRepository = mockk(relaxed = true),
        chapterNumberOverrides = NoChapterNumberOverrides,
        copyMarks = InMemoryChapterCopyMarks(),
        localVolumes = NoLocalVolumes,
        volumePicks = NoVolumePicks,
        readingLog = NoReadingLog,
        readingPace = NoReadingPace,
        localNovelLanguages = NoLocalNovelLanguages,
    )

    /** Stores a bare device copy under a chosen [id], for a test that pins the id a restore writes under. */
    suspend fun insertBare(id: Long, url: String, source: Long) {
        driver.execute(
            null,
            "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, " +
                "state_initialized, user_reader_flags, user_chapter_flags, " +
                "state_cover_last_modified, user_favorite_at, remote_update_strategy, " +
                "state_chapter_fetch_interval, user_notes, remote_memo) VALUES ($id, $source, " +
                "'$url', '', 0, 0, 0, 0, 0, NULL, 0, 0, '', '{}')",
            0,
        ).await()
    }

    /** Stores [manga] as the device's copy and returns its id. */
    @IgnorableReturnValue
    suspend fun insert(manga: Manga): Long = database.mangaQueries.insertReturningId(
        sourceId = manga.source,
        remoteUrl = manga.url,
        remoteArtist = manga.artist,
        remoteAuthor = manga.author,
        remoteDescription = manga.description,
        remoteGenre = manga.genre,
        remoteTitle = manga.title,
        remoteStatus = manga.status,
        remoteCover = manga.thumbnailUrl,
        userFavoriteAt = manga.favoriteAt,
        stateChapterLastUpdate = manga.lastUpdate,
        stateChapterNextUpdate = manga.nextUpdate,
        stateChapterFetchInterval = manga.fetchInterval.toLong(),
        stateInitialized = manga.initialized,
        userReaderFlags = manga.viewerFlags,
        userChapterFlags = manga.chapterFlags,
        stateCoverLastModified = manga.coverLastModified,
        remoteUpdateStrategy = manga.updateStrategy,
        userNotes = manga.notes,
        remoteMemo = manga.memo,
    ).awaitAsOne()

    /** Stores [chapter] on the device and returns it with its id. */
    @IgnorableReturnValue
    suspend fun insert(
        chapter: Chapter,
    ): Chapter = chapters.updateFromRemote(emptyList(), listOf(chapter), emptyList()).single()

    override fun close() = driver.close()

    companion object {
        suspend fun create(wrap: (SqlDriver) -> SqlDriver = { it }): MangaRestoreHarness {
            val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
            Database.Schema.create(driver).await()
            val database = DatabaseBindings.providesDatabase(wrap(driver))
            return MangaRestoreHarness(driver, database)
        }
    }
}

/** The novel restore over [database]'s novels, chapters and history, with [copyMarks] to read back. */
internal fun novelBackupRestorer(
    database: Database,
    copyMarks: ChapterCopyMarkRepository,
    translationBackup: TranslationBackup = noTranslationBackup(),
) = NovelRestorer(
    tombstones = ChapterTombstoneRepositoryImpl(database),
    characters = FakeCharacterRepository(),
    translationBackup = translationBackup,
    manualOrder = FakeLibraryManualOrderRepository(),
    novelRepository = NovelRepositoryImpl(database),
    novelChapterRepository = NovelChapterRepositoryImpl(database),
    categoryRepository = mockk(relaxed = true),
    novelTrackRepository = NovelTrackRepositoryImpl(database),
    restoreMergeGroups = RestoreMergeGroups(
        mockk(relaxed = true),
        PassThroughTransactions,
        mockk(relaxed = true),
        mockk(relaxed = true),
    ),
    setCustomNovelInfo = mockk(relaxed = true),
    releases = ReleaseBackupStore(database),
    novelHistoryRepository = NovelHistoryRepositoryImpl(database),
    chapterNumberOverrides = ChapterNumberOverrideRepositoryImpl(database),
    copyMarks = copyMarks,
    localVolumes = NoLocalVolumes,
    volumePicks = NoVolumePicks,
    readingLog = ReadingLogRepositoryImpl(database),
    readingPace = ReadingPaceRepositoryImpl(database),
    localNovelLanguages = NoLocalNovelLanguages,
)
