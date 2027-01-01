package reikai.data.backup

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.data.backup.create.creators.MangaBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.NovelBackupCreator
import eu.kanade.tachiyomi.data.backup.mangaRestorer
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupChapterTombstone
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupNovelChapter
import eu.kanade.tachiyomi.data.backup.models.BackupTombstoneSession
import eu.kanade.tachiyomi.data.backup.restore.restorers.NovelRestorer
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.chapter.ChapterTombstoneRepositoryImpl
import reikai.data.exec
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.novel.NovelHistoryRepositoryImpl
import reikai.data.novel.NovelRepositoryImpl
import reikai.data.rows
import reikai.domain.backup.ReleaseDecision
import reikai.domain.chapter.ChapterTombstoneRepository
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.NoChapterNumberOverrides
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.chapter.NoVolumePicks
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.db.PassThroughTransactions
import reikai.domain.library.ContentType
import reikai.domain.library.FakeLibraryHiddenRepository
import reikai.domain.library.FakeLibraryManualOrderRepository
import reikai.domain.library.StoredType
import reikai.domain.merge.RestoreMergeGroups
import reikai.domain.novel.local.NoLocalNovelLanguages
import reikai.domain.novel.model.Novel
import reikai.domain.reader.ChapterProgress
import reikai.domain.readinglog.NoReadingLog
import reikai.domain.readinglog.NoReadingPace
import reikai.domain.translate.noTranslationBackup
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.history.HistoryRepositoryImpl
import tachiyomi.domain.manga.model.Manga

/**
 * A removed local chapter's kept reading state travels in a backup, for both types: the backup carries it
 * whole with its sessions, a restore brings it back, and a restored chapter meets the state waiting for it
 * on the device. The fold a restore applies is ChapterTombstoneFoldConformanceTest's.
 */
class ChapterTombstoneBackupTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database

    @BeforeEach
    fun setUp() = runTest {
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        database = DatabaseBindings.providesDatabase(driver)
    }

    @AfterEach
    fun tearDown() = driver.close()

    /** Field 2 held the chapter number, which kept states no longer store. */
    @Test
    fun `an older backup's kept state that carries a chapter number still reads`() {
        val older = ProtoBuf.encodeToByteArray(OlderTombstone.serializer(), OlderTombstone("/c5", 5.0, true))

        ProtoBuf.decodeFromByteArray(BackupChapterTombstone.serializer(), older).let { it.url to it.read } shouldBe
            ("/c5" to true)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a kept range survives a backup round trip without history`(type: Type) = runTest {
        type.seed(driver)
        val edit = ReleaseDecision("coverage", false, "5:6:1:1", "device", 2)
        val gone = BackupChapterTombstone(url = "/c5", coverage = edit, releaseKey = "release")
        type.restore(database, tombstones = listOf(gone), chapters = emptyList())

        val backup = type.backedUp(database, ChapterTombstoneRepositoryImpl(database), history = false)
        val encoded = ProtoBuf.encodeToByteArray(BackupChapterTombstone.serializer(), backup.tombstones.single())
        val carried = ProtoBuf.decodeFromByteArray(BackupChapterTombstone.serializer(), encoded)
        carried.coverage shouldBe edit
        carried.releaseKey shouldBe "release"
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a malformed range cannot attach to a kept file but its progress survives`(type: Type) = runTest {
        type.seed(driver)
        val edit = ReleaseDecision("coverage", false, "45:46:2:3", "device", 2)
        val gone = BackupChapterTombstone(url = "/c5", read = true, coverage = edit)
        type.restore(database, tombstones = listOf(gone), chapters = emptyList())

        val backup = type.backedUp(database, ChapterTombstoneRepositoryImpl(database))
        val held = backup.tombstones.single()
        (held.coverage to held.read) shouldBe (null to true)
    }

    /** Without them another device could not tell an unread made on purpose from a chapter never read. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a backup carries a missing file's read and bookmark decisions`(type: Type) = runTest {
        type.seed(driver)
        val decisions = listOf(
            ReleaseDecision("read", false, "1", "phone", 2),
            ReleaseDecision("bookmark", false, "0", "phone", 3),
        )
        val gone = BackupChapterTombstone(url = "/c5", read = true, flags = decisions, releaseKey = "release")
        type.restore(database, tombstones = listOf(gone), chapters = emptyList())

        val backup = type.backedUp(database, ChapterTombstoneRepositoryImpl(database), history = false)

        backup.tombstones.single().flags.toSet() shouldBe decisions.toSet()
    }

    /** Cleared, at odds with the state beside it, by no device, or never numbered. */
    @ParameterizedTest
    @CsvSource("true, 1, phone, 2", "false, 0, phone, 2", "false, 1, ' ', 2", "false, 1, phone, 0")
    fun `a malformed decision in a backup is dropped and a sound one beside it kept`(
        cleared: Boolean,
        value: String,
        origin: String,
        revision: Long,
    ) {
        val malformed = ReleaseDecision("read", cleared, value, origin, revision)
        val sound = ReleaseDecision("bookmark", false, "0", "phone", 3)

        BackupChapterTombstone("/c5", read = true, flags = listOf(malformed, sound))
            .toChapterTombstone(maxProgress = 10_000L).flags shouldBe listOf(sound)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a backup carries a kept state with its history and sessions`(type: Type) = runTest {
        type.seed(driver)
        type.tombstone(driver)

        val carried = type.backedUp(database, ChapterTombstoneRepositoryImpl(database)).tombstones.map {
            Triple(it.url, it.historyReadAt to it.historyDuration, it.sessions.map { s -> s.endedAt })
        }

        carried shouldBe listOf(Triple("/c5", 200L to 90L, listOf(2_000L)))
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a backup with History after a clear keeps the missing chapter without its activity`(type: Type) = runTest {
        type.seed(driver)
        type.tombstone(driver)

        when (type) {
            Type.MANGA -> HistoryRepositoryImpl(database).deleteAllHistory()
            Type.NOVEL -> NovelHistoryRepositoryImpl(database).deleteAllNovelHistory()
        } shouldBe true

        val kept = type.backedUp(database, ChapterTombstoneRepositoryImpl(database)).tombstones.single()
        kept.progress shouldBe 3L
        kept.historyReadAt shouldBe 0L
        kept.historyDuration shouldBe null
        kept.sessions shouldBe emptyList()
        kept.listenedMs shouldBe type.clearedListenedMs
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a backup without History carries a kept state without its history, sessions or listened time`(type: Type) =
        runTest {
            type.seed(driver)
            type.tombstone(driver)

            val carried = type.backedUp(database, ChapterTombstoneRepositoryImpl(database), history = false)
                .tombstones.map {
                    Triple(it.url, listOf(it.historyReadAt, it.historyDuration, it.listenedMs), it.sessions)
                }

            carried shouldBe listOf(Triple("/c5", listOf(0L, null, null), emptyList()))
        }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a backup without Chapters carries no kept state, even with History`(type: Type) = runTest {
        type.seed(driver)
        type.tombstone(driver)

        type.backedUp(database, ChapterTombstoneRepositoryImpl(database), chapters = false).tombstones shouldBe
            emptyList()
    }

    /** The creator reads chapters and kept states in two queries; a refresh can capture a chapter between them. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter captured between the backup's two reads is still in the backup`(type: Type) = runTest {
        type.seed(driver)
        type.restore(database, tombstones = emptyList(), chapters = listOf("/c5"))
        val real = ChapterTombstoneRepositoryImpl(database)
        var captured = false
        val capturingAfterItsRead = object : ChapterTombstoneRepository by real {
            override suspend fun getByOwners(contentType: StoredType, ownerIds: List<Long>) =
                real.getByOwners(contentType, ownerIds).also {
                    if (!captured) {
                        captured = true
                        type.tombstone(driver)
                        driver.exec(type.deleteChapterStatement)
                    }
                }
        }

        val backed = type.backedUp(database, capturingAfterItsRead, history = false)

        (backed.chapterUrls + backed.tombstones.map { it.url }).contains("/c5") shouldBe true
    }

    /** Read apart, a chapter captured between the chapters and its history would lose that history. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `kept states are read in the one snapshot that holds the chapters and history`(type: Type) = runTest {
        type.seed(driver)
        type.tombstone(driver)
        val real = ChapterTombstoneRepositoryImpl(database)
        val inSnapshot = mutableListOf<Boolean>()
        val watching = object : ChapterTombstoneRepository by real {
            override suspend fun getByOwners(contentType: StoredType, ownerIds: List<Long>) =
                real.getByOwners(contentType, ownerIds).also { inSnapshot += driver.currentTransaction() != null }
        }

        val backed = type.backedUp(database, watching)

        backed.tombstones.map { it.url to it.historyReadAt } shouldBe listOf("/c5" to 200L)
        inSnapshot shouldBe listOf(true)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a restore brings a kept state back with its sessions`(type: Type) = runTest {
        type.seed(driver)

        type.restore(database, tombstones = listOf(TOMBSTONE), chapters = emptyList())

        (type.tombstoneUrls(driver) to type.sessionCount(driver)) shouldBe (listOf("/c5") to 1L)
    }

    /** A kept state's sessions come from a file, so they pass the reading log's own check, as restored sessions do. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a restore drops a kept state's sessions the reading log would not keep`(type: Type) = runTest {
        type.seed(driver)
        val corrupt = BackupChapterTombstone(
            url = "/c5",
            sessions = listOf(
                BackupTombstoneSession(2_000, 40),
                BackupTombstoneSession(3_000, -1),
                BackupTombstoneSession(4_000, Long.MAX_VALUE),
                BackupTombstoneSession(Long.MAX_VALUE, 40),
            ),
        )

        type.restore(database, tombstones = listOf(corrupt), chapters = emptyList())

        type.sessionCount(driver) shouldBe 1L
    }

    /** A kept state's progress comes from a file, so it is held to the type's range, as a backed-up chapter's is. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a restored kept state's progress past its type's range is held to the end`(type: Type) = runTest {
        type.seed(driver)

        type.restore(
            database,
            tombstones = listOf(BackupChapterTombstone(url = "/c5", progress = Long.MAX_VALUE)),
            chapters = emptyList(),
        )

        type.progress(driver) shouldBe type.maxProgress
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a restored chapter spends the kept state waiting at its url`(type: Type) = runTest {
        type.seed(driver)
        type.tombstone(driver)

        type.restore(database, tombstones = emptyList(), chapters = listOf("/c5"))

        (type.readUrls(driver) to type.tombstoneUrls(driver)) shouldBe (listOf("/c5") to emptyList())
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a restored kept state lands on the row the device holds at its url`(type: Type) = runTest {
        type.seed(driver)
        type.restore(database, tombstones = emptyList(), chapters = listOf("/c5"))

        type.restore(database, tombstones = listOf(TOMBSTONE), chapters = emptyList())

        (type.readUrls(driver) to type.tombstoneUrls(driver)) shouldBe (listOf("/c5") to emptyList())
    }

    @Serializable
    class OlderBackupManga(@ProtoNumber(1) var source: Long, @ProtoNumber(2) var url: String)

    @Serializable
    class OlderBackupNovel(@ProtoNumber(1) var source: String, @ProtoNumber(2) var url: String)

    @Test
    fun `an older reader skips the kept states`() {
        val manga = ProtoBuf.encodeToByteArray(
            BackupManga.serializer(),
            BackupManga(source = 1L, url = "u", chapterTombstones = listOf(TOMBSTONE)),
        )
        val novel = ProtoBuf.encodeToByteArray(
            BackupNovel.serializer(),
            BackupNovel(source = "src", url = "u", chapterTombstones = listOf(TOMBSTONE)),
        )

        listOf(
            ProtoBuf.decodeFromByteArray(OlderBackupManga.serializer(), manga).url,
            ProtoBuf.decodeFromByteArray(OlderBackupNovel.serializer(), novel).url,
        ) shouldBe listOf("u", "u")
    }

    enum class Type(val contentType: ContentType, val clearedListenedMs: Long?) {
        MANGA(ContentType.MANGA, null) {
            override val seedStatement =
                "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, state_initialized, " +
                    "user_reader_flags, user_chapter_flags, state_cover_last_modified, user_favorite_at, " +
                    "remote_update_strategy, state_chapter_fetch_interval, user_notes, remote_memo) VALUES " +
                    "(1, 1, 'u', 'T', 0, 0, 0, 0, 0, 0, 0, 0, '', '{}')"
            override val tombstoneStatements = listOf(
                "INSERT INTO manga_chapter_tombstone(manga_id, url, read, bookmark, last_page_read, " +
                    "page_count, date_fetch, history_read_at, history_read_duration, removed_at) " +
                    "VALUES (1, '/c5', 1, 0, 3, 20, 500, 200, 90, 7)",
                "INSERT INTO manga_chapter_tombstone_session(manga_id, url, ended_at, duration) " +
                    "VALUES (1, '/c5', 2000, 40)",
            )
            override val tombstoneUrlQuery = "SELECT url FROM manga_chapter_tombstone ORDER BY url"
            override val progressQuery = "SELECT last_page_read FROM manga_chapter_tombstone"
            override val maxProgress = Int.MAX_VALUE.toLong()
            override val sessionCountQuery = "SELECT count(*) FROM manga_chapter_tombstone_session"
            override val readUrlQuery = "SELECT remote_url FROM chapter WHERE user_read = 1 ORDER BY remote_url"

            override val deleteChapterStatement = "DELETE FROM chapter WHERE remote_url = '/c5'"

            override suspend fun backedUp(
                database: Database,
                tombstones: ChapterTombstoneRepository,
                chapters: Boolean,
                history: Boolean,
            ) =
                BackupManga(source = 1L, url = "u").also { backup ->
                    val batch = listOf(Manga.create().copy(id = 1) to backup)
                    MangaBackupCreator(
                        libraryHides = FakeLibraryHiddenRepository(),
                        characters = FakeCharacterRepository(),
                        translationBackup = noTranslationBackup(),
                        manualOrder = FakeLibraryManualOrderRepository(),
                        mangaRepository = mockk(),
                        chapterRepository = ChapterRepositoryImpl(database),
                        trackRepository = mockk(),
                        categoryRepository = mockk(),
                        releases = ReleaseBackupStore(database),
                        mangaMetadataRepository = mockk(),
                        customMangaInfoRepository = mockk(),
                        getFavorites = mockk(),
                        getManga = mockk(),
                        mergeGroupRepository = mockk(),
                        localVolumes = NoLocalVolumes,
                        volumePicks = NoVolumePicks,
                        tombstones = tombstones,
                    ).run {
                        if (chapters) chapters(batch, history)
                        if (history && !chapters) history(batch)
                    }
                }.let { Backed(it.chapters.map { chapter -> chapter.url }, it.chapterTombstones) }

            override suspend fun restore(
                database: Database,
                tombstones: List<BackupChapterTombstone>,
                chapters: List<String>,
            ) {
                mangaRestorer(database).restore(
                    listOf(
                        BackupManga(
                            source = 1L,
                            url = "u",
                            title = "T",
                            chapters = chapters.map { BackupChapter(url = it, name = "C", chapterNumber = 5f) },
                            chapterTombstones = tombstones,
                        ),
                    ),
                    emptyList(),
                )
            }
        },
        NOVEL(ContentType.NOVELS, 0L) {
            override val seedStatement =
                "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                    "VALUES (1, 'src', 'u', 'T', 0, 0, 0, 0)"
            override val tombstoneStatements = listOf(
                "INSERT INTO novel_chapter_tombstone(novel_id, url, read, bookmark, " +
                    "last_text_progress, words, listened_ms, date_fetch, history_last_read, history_time_read, " +
                    "removed_at) " +
                    "VALUES (1, '/c5', 1, 0, 3, 20, 5, 500, 200, 90, 7)",
                "INSERT INTO novel_chapter_tombstone_session(novel_id, url, ended_at, duration) " +
                    "VALUES (1, '/c5', 2000, 40)",
            )
            override val tombstoneUrlQuery = "SELECT url FROM novel_chapter_tombstone ORDER BY url"
            override val progressQuery = "SELECT last_text_progress FROM novel_chapter_tombstone"
            override val maxProgress = ChapterProgress.Percent.FULL
            override val sessionCountQuery = "SELECT count(*) FROM novel_chapter_tombstone_session"
            override val readUrlQuery = "SELECT url FROM novel_chapters WHERE read = 1 ORDER BY url"

            override val deleteChapterStatement = "DELETE FROM novel_chapters WHERE url = '/c5'"

            override suspend fun backedUp(
                database: Database,
                tombstones: ChapterTombstoneRepository,
                chapters: Boolean,
                history: Boolean,
            ) =
                BackupNovel(source = "src", url = "u").also { backup ->
                    val batch = listOf(Novel.create().copy(id = 1) to backup)
                    NovelBackupCreator(
                        libraryHides = FakeLibraryHiddenRepository(),
                        characters = FakeCharacterRepository(),
                        translationBackup = noTranslationBackup(),
                        manualOrder = FakeLibraryManualOrderRepository(),
                        novelRepository = mockk(),
                        novelChapterRepository = NovelChapterRepositoryImpl(database),
                        categoryRepository = mockk(),
                        novelTrackRepository = mockk(),
                        mergeGroupRepository = mockk(),
                        customNovelInfoRepository = mockk(),
                        releases = ReleaseBackupStore(database),
                        novelSourceManager = mockk(),
                        localVolumes = NoLocalVolumes,
                        volumePicks = NoVolumePicks,
                        readingPace = NoReadingPace,
                        localNovelLanguages = NoLocalNovelLanguages,
                        tombstones = tombstones,
                    ).run {
                        if (chapters) chapters(batch, history)
                        if (history && !chapters) history(batch)
                    }
                }.let { Backed(it.chapters.map { chapter -> chapter.url }, it.chapterTombstones) }

            override suspend fun restore(
                database: Database,
                tombstones: List<BackupChapterTombstone>,
                chapters: List<String>,
            ) {
                NovelRestorer(
                    manualOrder = FakeLibraryManualOrderRepository(),
                    novelRepository = NovelRepositoryImpl(database),
                    novelChapterRepository = NovelChapterRepositoryImpl(database),
                    categoryRepository = mockk(relaxed = true),
                    novelTrackRepository = mockk(relaxed = true),
                    restoreMergeGroups = RestoreMergeGroups(
                        mockk(relaxed = true),
                        PassThroughTransactions,
                        mockk(relaxed = true),
                        mockk(relaxed = true),
                    ),
                    setCustomNovelInfo = mockk(relaxed = true),
                    releases = ReleaseBackupStore(database),
                    novelHistoryRepository = NovelHistoryRepositoryImpl(database),
                    chapterNumberOverrides = NoChapterNumberOverrides,
                    copyMarks = InMemoryChapterCopyMarks(),
                    localVolumes = NoLocalVolumes,
                    volumePicks = NoVolumePicks,
                    readingLog = NoReadingLog,
                    readingPace = NoReadingPace,
                    localNovelLanguages = NoLocalNovelLanguages,
                    tombstones = ChapterTombstoneRepositoryImpl(database),
                    characters = FakeCharacterRepository(),
                    translationBackup = noTranslationBackup(),
                ).restore(
                    BackupNovel(
                        source = "src",
                        url = "u",
                        title = "T",
                        chapters = chapters.map { BackupNovelChapter(url = it, name = "C", chapterNumber = 5.0) },
                        chapterTombstones = tombstones,
                    ),
                    emptyList(),
                )
            }
        },
        ;

        abstract val seedStatement: String
        abstract val tombstoneStatements: List<String>
        abstract val tombstoneUrlQuery: String
        abstract val progressQuery: String
        abstract val maxProgress: Long
        abstract val sessionCountQuery: String
        abstract val readUrlQuery: String

        /**
         * The owner's chapters and kept states as the type's creator writes them, reading tombstones from [tombstones].
         * [chapters] and [history] are the backup's two options, whose parts run in that order.
         */
        abstract suspend fun backedUp(
            database: Database,
            tombstones: ChapterTombstoneRepository,
            chapters: Boolean = true,
            history: Boolean = true,
        ): Backed

        /** The row at /c5 removed, as a refresh removes a chapter whose file is gone. */
        abstract val deleteChapterStatement: String

        /** What a creator wrote for the owner: its chapters' urls and its kept states. */
        class Backed(val chapterUrls: List<String>, val tombstones: List<BackupChapterTombstone>)

        /** A restore of the backup's [tombstones] and unread [chapters] onto this database. */
        abstract suspend fun restore(
            database: Database,
            tombstones: List<BackupChapterTombstone>,
            chapters: List<String>,
        )

        suspend fun seed(driver: JdbcSqliteDriver) = driver.exec(seedStatement)

        suspend fun tombstone(driver: JdbcSqliteDriver) = tombstoneStatements.forEach { driver.exec(it) }

        suspend fun tombstoneUrls(driver: JdbcSqliteDriver) = driver.rows(tombstoneUrlQuery) { it.getString(0)!! }

        suspend fun sessionCount(driver: JdbcSqliteDriver) = driver.rows(sessionCountQuery) { it.getLong(0)!! }.single()

        suspend fun readUrls(driver: JdbcSqliteDriver) = driver.rows(readUrlQuery) { it.getString(0)!! }

        suspend fun progress(driver: JdbcSqliteDriver) = driver.rows(progressQuery) { it.getLong(0)!! }.single()
    }

    companion object {
        private val TOMBSTONE = BackupChapterTombstone(
            url = "/c5",
            read = true,
            progress = 3,
            length = 20,
            dateFetch = 500,
            historyReadAt = 200,
            historyDuration = 90,
            sessions = listOf(BackupTombstoneSession(2_000, 40)),
            removedAt = 7,
        )
    }
}

@Serializable
private class OlderTombstone(
    @ProtoNumber(1) val url: String,
    @ProtoNumber(2) val chapterNumber: Double,
    @ProtoNumber(3) val read: Boolean,
)
