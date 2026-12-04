package reikai.data.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.data.backup.create.creators.NovelBackupCreator
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.novel.NovelHistoryRepositoryImpl
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.NoChapterNumberOverrides
import reikai.domain.chapter.NoChapterTombstoneRepository
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.chapter.NoVolumePicks
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.library.FakeLibraryHiddenRepository
import reikai.domain.library.FakeLibraryManualOrderRepository
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.local.NoLocalNovelLanguages
import reikai.domain.novel.model.Novel
import reikai.domain.readinglog.NoReadingLog
import reikai.domain.readinglog.NoReadingPace
import reikai.domain.translate.noTranslationBackup
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.History

/**
 * A history row cleared from History keeps its reading time, which the Stats total counts, so the
 * backup has to carry it too or a restore loses that time. Mihon's manga read writes every row.
 */
class NovelHistoryBackupTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database

    @BeforeEach
    fun setUp() {
        runTest {
            driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
            Database.Schema.create(driver).await()
            database = DatabaseBindings.providesDatabase(driver)
        }
    }

    @AfterEach
    fun tearDown() {
        driver.close()
    }

    @Test
    fun `a history row cleared from History is backed up with its reading time`() = runTest {
        listOf(
            "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, " +
                "favorite_at) VALUES (1, 'src', 'novel', 'title', 0, 0, 0, 0)",
            "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, chapter_number, " +
                "source_order, date_fetch, date_upload) VALUES (10, 1, 'chapter', 'c', 1, 0, 1, 0, 0, 0)",
            "INSERT INTO novel_history(chapter_id, last_read, time_read) VALUES (10, NULL, 500)",
        ).forEach { driver.execute(null, it, 0).await() }
        val backup = BackupNovel(source = "src", url = "novel")

        creator().history(listOf(Novel.create().copy(id = 1L) to backup))

        backup.history.map { it.url to it.readDuration } shouldBe listOf("chapter" to 500L)
    }

    @Test
    fun `history is keyed by chapter url without reading the chapter list again`() = runTest {
        listOf(
            "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, " +
                "favorite_at) VALUES (1, 'src', 'novel', 'title', 0, 0, 0, 0)",
            "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, chapter_number, " +
                "source_order, date_fetch, date_upload) VALUES (10, 1, 'chapter', 'c', 1, 0, 1, 0, 0, 0)",
            "INSERT INTO novel_history(chapter_id, last_read, time_read) VALUES (10, 300, 500)",
        ).forEach { driver.execute(null, it, 0).await() }
        val backup = BackupNovel(source = "src", url = "novel")

        // A strict mock: the chapters part already reads the list, so the history part must not.
        creator(chapters = mockk()).history(listOf(Novel.create().copy(id = 1L) to backup))

        backup.history.map { Triple(it.url, it.lastRead, it.readDuration) } shouldBe
            listOf(Triple("chapter", 300L, 500L))
    }

    private fun creator(chapters: NovelChapterRepository = NovelChapterRepositoryImpl(database)) = NovelBackupCreator(

        libraryHides = FakeLibraryHiddenRepository(),
        tombstones = NoChapterTombstoneRepository,
        characters = FakeCharacterRepository(),
        translationBackup = noTranslationBackup(),
        manualOrder = FakeLibraryManualOrderRepository(),
        novelRepository = mockk(),
        novelChapterRepository = chapters,
        categoryRepository = mockk(),
        novelTrackRepository = mockk(),
        mergeGroupRepository = mockk(),
        customNovelInfoRepository = mockk(),
        novelHistoryRepository = NovelHistoryRepositoryImpl(database),
        novelSourceManager = mockk(),
        chapterNumberOverrides = NoChapterNumberOverrides,
        copyMarks = InMemoryChapterCopyMarks(),
        localVolumes = NoLocalVolumes,
        volumePicks = NoVolumePicks,
        readingLog = NoReadingLog,
        readingPace = NoReadingPace,
        localNovelLanguages = NoLocalNovelLanguages,
    )
}
