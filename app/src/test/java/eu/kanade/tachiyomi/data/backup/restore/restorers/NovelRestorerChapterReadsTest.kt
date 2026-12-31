package eu.kanade.tachiyomi.data.backup.restore.restorers

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupNovelChapter
import eu.kanade.tachiyomi.data.backup.models.BackupNovelHistory
import io.kotest.matchers.shouldBe
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.data.backup.ReleaseBackupStore
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.novel.NovelHistoryRepositoryImpl
import reikai.data.novel.NovelRepositoryImpl
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.NoChapterNumberOverrides
import reikai.domain.chapter.NoChapterTombstoneRepository
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.chapter.NoVolumePicks
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.db.PassThroughTransactions
import reikai.domain.library.FakeLibraryManualOrderRepository
import reikai.domain.merge.RestoreMergeGroups
import reikai.domain.novel.local.NoLocalNovelLanguages
import reikai.domain.readinglog.NoReadingLog
import reikai.domain.readinglog.NoReadingPace
import reikai.domain.translate.noTranslationBackup
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings

/**
 * A novel's restore reads its chapter list once and works from that, the chapters it inserts included,
 * for the update prediction and for placing each history row. Runs the real restorer over real SQL.
 */
class NovelRestorerChapterReadsTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database
    private lateinit var chapters: NovelChapterRepositoryImpl

    @BeforeEach
    fun setUp() = runTest {
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        database = DatabaseBindings.providesDatabase(driver)
        chapters = spyk(NovelChapterRepositoryImpl(database))
        listOf(
            "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, " +
                "favorite_at) VALUES (1, 'src', 'u', 'T', 0, 0, 0, 0)",
            "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, last_text_progress, " +
                "chapter_number, source_order, date_fetch, date_upload) VALUES (1, 1, 'c1', 'C1', 1, 0, 0, 1.0, " +
                "3, 0, ${day(11)})",
        ).forEach { driver.execute(null, it, 0).await() }
    }

    @AfterEach
    fun tearDown() {
        driver.close()
    }

    @Test
    fun `the chapter list is read once`() = runTest {
        restore()

        coVerify(exactly = 1) { val _ = chapters.getByNovelId(1L) }
        coVerify(exactly = 0) { val _ = chapters.getByUrlAndNovelId(any(), any()) }
    }

    @Test
    fun `history lands on the chapters already stored and on the ones the restore inserts`() = runTest {
        restore()

        val urlById = NovelChapterRepositoryImpl(database).getByNovelId(1L).associate { it.id to it.url }
        NovelHistoryRepositoryImpl(database).getHistoryByNovelId(1L)
            .map { Triple(urlById[it.chapterId], it.readAt?.toEpochMilliseconds(), it.readDuration) }
            .sortedBy { it.first } shouldBe listOf(Triple("c1", 100L, 5L), Triple("c4", 200L, 7L))
    }

    @Test
    fun `the update prediction counts the chapters the restore inserts`() = runTest {
        restore()

        // Four chapters two days apart; the one already stored alone would predict the default week.
        NovelRepositoryImpl(database).getById(1L)?.fetchInterval shouldBe 2
    }

    @Test
    fun `the update prediction leaves out the groups the reader hides`() = runTest {
        // Only the last chapter names a group, so hiding the rest leaves one date and the default week.
        restore(excluded = listOf(""))

        NovelRepositoryImpl(database).getById(1L)?.fetchInterval shouldBe 7
    }

    @Test
    fun `restoring exclusions keeps device choices and does not hide a joint release with a visible group`() = runTest {
        chapters.setExcludedScanlators(1L, setOf(""))
        restore(excluded = listOf("A"))
        restore(excluded = listOf("A"))
        restore()

        chapters.getExcludedScanlators(1L) shouldBe setOf("", "A")
        chapters.getByNovelId(1L, applyScanlatorFilter = true).map { it.url } shouldBe listOf("c4")
        chapters.getByNovelId(1L).size shouldBe 4
    }

    private suspend fun restore(excluded: List<String> = emptyList()) = NovelRestorer(

        tombstones = NoChapterTombstoneRepository,
        characters = FakeCharacterRepository(),
        translationBackup = noTranslationBackup(),
        manualOrder = FakeLibraryManualOrderRepository(),
        novelRepository = NovelRepositoryImpl(database),
        novelChapterRepository = chapters,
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
    ).restore(
        BackupNovel(
            source = "src",
            url = "u",
            title = "T",
            excludedScanlators = excluded,
            chapters = listOf(
                BackupNovelChapter(url = "c1", name = "C1", chapterNumber = 1.0, sourceOrder = 3, dateUpload = day(11)),
                BackupNovelChapter(url = "c2", name = "C2", chapterNumber = 2.0, sourceOrder = 2, dateUpload = day(13)),
                BackupNovelChapter(url = "c3", name = "C3", chapterNumber = 3.0, sourceOrder = 1, dateUpload = day(15)),
                BackupNovelChapter(
                    url = "c4",
                    name = "C4",
                    chapterNumber = 4.0,
                    sourceOrder = 0,
                    dateUpload = day(17),
                    scanlator = "A, B",
                    scanlators = listOf("A", "B"),
                ),
            ),
            history = listOf(
                BackupNovelHistory(url = "c1", lastRead = 100L, readDuration = 5L),
                BackupNovelHistory(url = "c4", lastRead = 200L, readDuration = 7L),
            ),
        ),
        emptyList(),
    )

    // Noon UTC, so the two-day gaps hold in whatever zone the prediction reads them in.
    private fun day(day: Int) = (day - 1) * 86_400_000L + 12 * 3_600_000L + JAN_1_2026
}

private const val JAN_1_2026 = 1_767_225_600_000L
