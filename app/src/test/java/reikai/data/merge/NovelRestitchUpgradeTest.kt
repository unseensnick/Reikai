package reikai.data.merge

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.data.backup.create.creators.NovelBackupCreator
import eu.kanade.tachiyomi.data.backup.restore.restorers.NovelRestorer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import reikai.data.backup.ReleaseBackupStore
import reikai.data.chapter.ChapterCopyMarkRepositoryImpl
import reikai.data.chapter.ChapterNumberOverrideRepositoryImpl
import reikai.data.exec
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.novel.NovelHistoryRepositoryImpl
import reikai.data.novel.NovelRepositoryImpl
import reikai.data.rows
import reikai.domain.chapter.NoChapterTombstoneRepository
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.chapter.NoVolumePicks
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.db.PassThroughTransactions
import reikai.domain.library.ContentType
import reikai.domain.library.FakeLibraryHiddenRepository
import reikai.domain.library.FakeLibraryManualOrderRepository
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.merge.MergedChapterUnitRepository.GroupStitch
import reikai.domain.merge.MergedGroupCounts
import reikai.domain.merge.MergedGroupStitcher
import reikai.domain.merge.ReconcileMergedChapters
import reikai.domain.merge.RestoreMergeGroups
import reikai.domain.novel.NovelGroupStitcher
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.local.NoLocalNovelLanguages
import reikai.domain.readinglog.NoReadingLog
import reikai.domain.readinglog.NoReadingPace
import reikai.domain.translate.noTranslationBackup
import reikai.novel.source.NovelSourceManager
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import java.io.File

/**
 * 110.sqm on two merged novels whose stored lists show a misspelled title twice, through the real stitcher and
 * SQL. Reached from the 43.db snapshot, so the rows are in the shape an update finds them in.
 */
class NovelRestitchUpgradeTest {

    @TempDir
    lateinit var folder: File

    private val open = mutableListOf<JdbcSqliteDriver>()

    @AfterEach
    fun tearDown() {
        open.forEach { it.close() }
    }

    @Test
    fun `an update restitches every merged novel once and keeps what the user set`() = runTest {
        val library = stitchedBefore()

        library.migrate()
        library.reconcile()
        library.reconcile()

        library.stitched shouldBe listOf(1L, 2L)
        library.lists() shouldBe listOf(LISTED, LISTED)
        library.counts() shouldBe mapOf(1L to COUNTS, 2L to COUNTS)
    }

    @Test
    fun `without the update nothing restitches a group`() = runTest {
        val library = stitchedBefore()

        // Version 110 predates the new input queries. Check its original queue and the change
        // 110.sqm makes to the cached rows before continuing the rest of the chain.
        library.pending() shouldBe emptyList()
        library.stitched shouldBe emptyList()
        library.lists() shouldBe listOf(LISTED_BEFORE, LISTED_BEFORE)
        library.database.transaction { Database.Schema.migrate(library.driver, BEFORE, BEFORE + 1).await() }
        library.pending() shouldBe listOf(1L, 2L)
        library.lists() shouldBe listOf(LISTED_BEFORE, LISTED_BEFORE)
    }

    @Test
    fun `a restitch cut off after one group goes on with the other`() = runTest {
        val library = stitchedBefore()
        library.migrate()

        library.cutOffAt = 2L
        val _ = shouldThrow<CancellationException> { library.reconcile() }
        // Migration 118 discarded the incompatible old rows. The second group is still pending.
        library.lists() shouldBe listOf(LISTED)
        library.pending() shouldBe listOf(2L)
        library.cutOffAt = null
        library.reconcile()

        library.stitched shouldBe listOf(1L, 2L)
        library.lists() shouldBe listOf(LISTED, LISTED)
    }

    @Test
    fun `a new install and a restored backup list the same chapters as the update`() = runTest {
        val updated = stitchedBefore()
        updated.migrate()
        updated.reconcile()
        val installed = library(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(installed.driver).await()
        installed.seed()
        installed.reconcile()
        val restored = library(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(restored.driver).await()
        restored.restoreBackupOf(updated)
        restored.reconcile()

        listOf(installed, restored).map { it.lists() to it.counts() } shouldBe
            List(2) { updated.lists() to updated.counts() }
    }

    /** The old reader stored separate rows for the misspelled copies. */
    private suspend fun TestScope.stitchedBefore(): Library {
        val file = File(folder, "library.db")
        File("../data/src/main/sqldelight/43.db").copyTo(file)
        val library = library("jdbc:sqlite:${file.absolutePath}")
        library.database.transaction { Database.Schema.migrate(library.driver, 43, BEFORE).await() }
        library.seed()
        library.seedOldLists()
        return library
    }

    private fun TestScope.library(url: String) = Library(JdbcSqliteDriver(url).also { open += it }, this)

    private class Library(val driver: JdbcSqliteDriver, scope: TestScope) {
        val database = DatabaseBindings.providesDatabase(driver)
        val stitched = mutableListOf<Long>()

        /** The group whose stitch the process dies in. */
        var cutOffAt: Long? = null

        private val groups = MergeGroupRepositoryImpl(database)
        private val units = MergedChapterUnitRepositoryImpl(database)
        private val novels = NovelRepositoryImpl(database)
        private val chapters = NovelChapterRepositoryImpl(database)
        private val corrections = ChapterNumberOverrideRepositoryImpl(database)
        private val marks = ChapterCopyMarkRepositoryImpl(database, scope.backgroundScope)
        private val preferences = ReikaiLibraryPreferences(InMemoryPreferenceStore())
        private val stitcher = NovelGroupStitcher(
            groups,
            novels,
            chapters,
            NovelMergeManager(groups, preferences, onMerged = {}) {},
            preferences,
            corrections,
            marks,
            mockk<NovelSourceManager>().also { manager -> coEvery { manager.langOf(any()) } returns "" },
        )

        private val counting = object : MergedGroupStitcher by stitcher {
            override suspend fun stitch(groupId: Long): GroupStitch {
                if (groupId == cutOffAt) throw CancellationException("the process died")
                stitched += groupId
                return stitcher.stitch(groupId)
            }
        }

        suspend fun seed() = SEED.forEach { driver.exec(it) }

        suspend fun migrate() = database.transaction {
            Database.Schema.migrate(driver, BEFORE, Database.Schema.version).await()
        }

        // A new one each time, as after a restart
        suspend fun reconcile() = ReconcileMergedChapters(units, setOf(counting)).await()

        // Current chapter queries need columns missing at version 110. Seed the actual old mapping
        // directly so a failed initial reconcile cannot leave an empty fixture.
        suspend fun seedOldLists() {
            driver.exec("DELETE FROM merged_group_pending WHERE group_id IN (1, 2)")
            for (group in 1L..2L) {
                val ranking = "legacy-$group"
                // insertNovel also reads availability now. Populate the old cache using only
                // the columns that existed at 110, then write its ranking and real row count.
                LISTED_BEFORE.forEachIndexed { unit, copies ->
                    copies.forEachIndexed { order, url ->
                        driver.exec(
                            "INSERT INTO merged_novel_chapter_unit(" +
                                "chapter_id, group_id, unit, copy_order, " +
                                "derived_name, derived_number, derived_order) " +
                                "SELECT C._id, $group, $unit, $order, C.name, C.chapter_number, C.source_order " +
                                "FROM novel_chapters C JOIN merge_group_novel M ON M.novel_id = C.novel_id " +
                                "WHERE M.group_id = $group AND C.url = '$url'",
                        )
                    }
                }
                database.merged_chapter_unitQueries.insertNovelRanking(group, ranking)
            }
        }

        suspend fun pending(): List<Long> =
            driver.rows("SELECT DISTINCT group_id FROM merged_group_pending ORDER BY group_id") { it.getLong(0)!! }

        /** Each group's rows in order, each as the urls of its copies. */
        suspend fun lists(): List<List<List<String>>> = driver.rows(
            "SELECT U.group_id, U.unit, C.url FROM merged_novel_chapter_unit U " +
                "JOIN novel_chapters C ON C._id = U.chapter_id ORDER BY U.group_id, U.unit, U.copy_order",
        ) { Triple(it.getLong(0)!!, it.getLong(1)!!, it.getString(2)!!) }
            .groupBy { it.first }.values
            .map { group -> group.groupBy { it.second }.values.map { row -> row.map { it.third } } }

        suspend fun counts(): Map<Long, MergedGroupCounts> = units.getGroupCounts(ContentType.NOVELS)

        suspend fun restoreBackupOf(other: Library) {
            val creator = other.backupCreator()
            val entries = other.novels.getFavorites().sortedBy { it.id }
            val backups = creator.base(entries)
            creator.chapters(entries.zip(backups))
            val restorer = restorer()
            backups.forEach { restorer.restore(it, emptyList()) }
            restorer.restoreMerges(creator.novelMerges(), prefEra = null)
        }

        private fun backupCreator() = NovelBackupCreator(
            libraryHides = FakeLibraryHiddenRepository(),
            tombstones = NoChapterTombstoneRepository,
            characters = FakeCharacterRepository(),
            translationBackup = noTranslationBackup(),
            manualOrder = FakeLibraryManualOrderRepository(),
            novelRepository = novels,
            novelChapterRepository = chapters,
            categoryRepository = mockk(),
            novelTrackRepository = mockk(),
            mergeGroupRepository = groups,
            customNovelInfoRepository = mockk(),
            releases = ReleaseBackupStore(database),
            novelSourceManager = mockk(),
            localVolumes = NoLocalVolumes,
            volumePicks = NoVolumePicks,
            readingPace = NoReadingPace,
            localNovelLanguages = NoLocalNovelLanguages,
        )

        private fun restorer() = NovelRestorer(
            tombstones = NoChapterTombstoneRepository,
            characters = FakeCharacterRepository(),
            translationBackup = noTranslationBackup(),
            manualOrder = FakeLibraryManualOrderRepository(),
            novelRepository = novels,
            novelChapterRepository = chapters,
            categoryRepository = mockk(relaxed = true),
            novelTrackRepository = mockk(relaxed = true),
            restoreMergeGroups = RestoreMergeGroups(
                groups,
                PassThroughTransactions,
                mockk(relaxed = true),
                mockk(relaxed = true),
            ),
            setCustomNovelInfo = mockk(relaxed = true),
            releases = ReleaseBackupStore(database),
            novelHistoryRepository = NovelHistoryRepositoryImpl(database),
            chapterNumberOverrides = corrections,
            copyMarks = marks,
            localVolumes = NoLocalVolumes,
            volumePicks = NoVolumePicks,
            readingLog = NoReadingLog,
            readingPace = NoReadingPace,
            localNovelLanguages = NoLocalNovelLanguages,
        )
    }

    companion object {
        /** The schema version 110.sqm migrates from. */
        private const val BEFORE = 110L

        /** By source, each chapter's shown number and title. The second source's 5 is listed as 15. */
        private val FIRST = listOf(
            1 to "Arrival",
            2 to "Quiet Harbour",
            3 to "Dinner",
            4 to "The Long Winter",
            5 to "The Silver Gate",
            6 to "Exile",
        )
        private val SECOND = listOf(
            1 to "Arrival",
            2 to "Quite Harbour",
            3 to "Feeding the Beast",
            4 to "The Long Winters",
            15 to "The Silver Gates",
            6 to "Exile",
        )

        private val LISTED = listOf(
            listOf("/a/1", "/b/1"),
            listOf("/a/2", "/b/2"),
            // Kept separate, so it follows the last chapter its source matched by itself
            listOf("/b/4"),
            // Joined by Same chapter
            listOf("/a/3", "/b/3"),
            listOf("/a/4"),
            // Matched at the number the user corrected
            listOf("/a/5", "/b/5"),
            listOf("/a/6", "/b/6"),
        )
        private val LISTED_BEFORE = LISTED.flatMap { row ->
            if (row.last() in setOf("/b/2", "/b/5")) row.map { listOf(it) } else listOf(row)
        }

        /** The second source's 2 is read, which its row in the merged list now shows. */
        private val COUNTS = MergedGroupCounts(total = 7, read = 1, bookmarked = 0)

        private val SEED = (1L..2L).flatMap { group ->
            val first = group * 2 - 1
            val second = group * 2
            listOf(first to FIRST, second to SECOND).flatMap { (novel, listed) ->
                val side = if (novel == first) "a" else "b"
                listOf(
                    "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                        "VALUES ($novel, '$side', '/n/$novel', 'n$group', 0, 1, 0, 1000)",
                ) + listed.mapIndexed { index, (number, title) ->
                    val place = index + 1
                    val read = if (side == "b" && place == 2) 1 else 0
                    "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, chapter_number, " +
                        "source_order, date_fetch) VALUES (${novel * 100 + place}, $novel, '/$side/$place', " +
                        "'Chapter $number: $title', $read, 0, ${if (number == 15) 5 else number}, $place, 0)"
                }
            } + listOf(
                "INSERT INTO merge_group(_id, content_type) VALUES ($group, 1)",
                "INSERT INTO merge_group_novel(group_id, novel_id) VALUES ($group, $first), ($group, $second)",
                "INSERT INTO novel_chapter_copy_mark(novel_id, url, copy_group) " +
                    "VALUES ($first, '/a/3', 7$group), ($second, '/b/3', 7$group), ($second, '/b/4', -1)",
                "INSERT INTO novel_chapter_number_override(novel_id, url, number, source_number) " +
                    "VALUES ($second, '/b/5', 5, 15)",
            )
        }
    }
}
