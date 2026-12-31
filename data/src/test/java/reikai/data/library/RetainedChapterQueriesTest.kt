package reikai.data.library

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.backup.ReleaseBackupStore
import reikai.data.chapter.ReleaseLedger
import reikai.data.chapter.ReleaseTransfers
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.domain.library.StoredType
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import reikai.data.library.DuplicateTitleMatchConformanceTest.Type as Duplicate
import reikai.data.library.NonLibraryEntryConformanceTest.Type as NonLibrary

class RetainedChapterQueriesTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database
    private lateinit var ledger: ReleaseLedger

    @BeforeEach
    fun setUp() = runTest {
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        val _ = driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
        database = DatabaseBindings.providesDatabase(driver)
        ledger = ReleaseLedger(database)
    }

    @AfterEach
    fun tearDown() {
        driver.close()
    }

    @ParameterizedTest
    @CsvSource("MANGA, true", "MANGA, false", "NOVELS, true", "NOVELS, false")
    fun `clear database spares only the owner of a file claim across matching ids`(
        type: StoredType,
        keepRead: Boolean,
    ) =
        runTest {
            val (owner, other) = when (type) {
                StoredType.MANGA -> NonLibrary.MANGA to NonLibrary.NOVEL
                StoredType.NOVELS -> NonLibrary.NOVEL to NonLibrary.MANGA
            }
            owner.seed(driver)
            other.seed(driver)
            val recovery = retain(type, owner = 4L, chapter = 4L)
            val transfers = ReleaseTransfers(ledger)
            transfers.protect(recovery, "root", "source/title/c4", "proof")

            owner.clear(database, keepRead)
            other.clear(database, keepRead)

            val remaining = owner.remaining(driver)
            remaining.contains(4L) shouldBe true
            remaining.contains(2L) shouldBe keepRead
            other.remaining(driver).contains(4L) shouldBe false
            transfers.claims(recovery).single().proof shouldBe "proof"
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `settings reserve only the former address until the release disappears`(type: StoredType) = runTest {
        val source = when (type) {
            StoredType.MANGA -> NonLibrary.MANGA
            StoredType.NOVELS -> NonLibrary.NOVEL
        }
        source.seed(driver)
        val row = ledger.rows(type, 4L).single { it.id == 4L }
        val addresses = ReleaseBackupStore(database)
        addresses.reservedAddresses(type) shouldBe emptyList()
        val queries = database.release_referenceQueries
        when (type) {
            StoredType.MANGA -> queries.putMangaAlias(row.id, "former")
            StoredType.NOVELS -> queries.putNovelAlias(row.id, "former")
        }
        addresses.reservedAddresses(type).map { it.second } shouldBe listOf("former")
        val _ = retain(type, 4L, row.id)
        addresses.reservedAddresses(type).map { it.second }.toSet() shouldBe setOf("former", row.url)
    }

    @ParameterizedTest
    @EnumSource(Duplicate::class)
    fun `only migration origins include retained chapters and omit displaced targets`(type: Duplicate) = runTest {
        seedDuplicate(type)
        val format = when (type) {
            Duplicate.MANGA -> StoredType.MANGA
            Duplicate.NOVEL -> StoredType.NOVELS
        }
        suspend fun chapters(includeUnavailable: Boolean) = when (type) {
            Duplicate.MANGA -> ChapterRepositoryImpl(database).getChaptersByMangaIds(listOf(2L), includeUnavailable)
                .getValue(2L).map { it.id }.toSet()
            Duplicate.NOVEL -> NovelChapterRepositoryImpl(database).getByNovelIds(listOf(2L), includeUnavailable)
                .getValue(2L).map { it.id }.toSet()
        }
        chapters(false) shouldBe setOf(2L)
        chapters(true) shouldBe setOf(1L, 2L)

        val rows = ledger.rows(format, 2L)
        val shadow = rows.single { it.id == 2L }
        val _ = ledger.link(format, rows.single { it.id == 1L }, shadow.url, shadow, "batch", 3L, false, false, null)

        chapters(true) shouldBe setOf(1L)
    }

    @ParameterizedTest
    @EnumSource(Duplicate::class)
    fun `duplicate counts omit retained chapters with or without an unrelated exclusion`(type: Duplicate) = runTest {
        seedDuplicate(type)

        type.duplicatesOfFirst(database) shouldBe listOf(2L to 1L)
        val _ = when (type) {
            Duplicate.MANGA -> database.excluded_scanlatorQueries.insert(2L, "Other")
            Duplicate.NOVEL -> database.novel_excluded_scanlatorQueries.insert(2L, "Other")
        }
        type.duplicatesOfFirst(database) shouldBe listOf(2L to 1L)
    }

    @Test
    fun `novel gaps ignore only excluded chapters that are still available`() = runTest {
        seedDuplicate(Duplicate.NOVEL)
        val chapters = NovelChapterRepositoryImpl(database)

        val _ = database.novel_excluded_scanlatorQueries.insert(2L, "Other")
        chapters.getExcludedChapterNumbers(listOf(2L)) shouldBe emptyList()
        // Both chapters are uncredited, but only chapter 2 is still available.
        val _ = database.novel_excluded_scanlatorQueries.insert(2L, "")
        chapters.getExcludedChapterNumbers(listOf(2L)) shouldBe listOf(2.0)
    }

    private suspend fun seedDuplicate(type: Duplicate) {
        type.seed(driver)
        val format = when (type) {
            Duplicate.MANGA -> StoredType.MANGA
            Duplicate.NOVEL -> StoredType.NOVELS
        }
        val _ = retain(format, owner = 2L, chapter = 1L)
    }

    private suspend fun retain(type: StoredType, owner: Long, chapter: Long): Long {
        val row = ledger.rows(type, owner).single { it.id == chapter }
        return ledger.retain(type, row, at = 2L, confirm = false)
    }
}
