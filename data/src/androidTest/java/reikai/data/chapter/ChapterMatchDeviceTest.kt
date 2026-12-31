package reikai.data.chapter

import android.util.Log
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import androidx.test.platform.app.InstrumentationRegistry
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlSchema
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.recovery.checkDatabase
import reikai.data.recovery.connection
import reikai.data.recovery.number
import reikai.data.recovery.upgradeDatabase
import reikai.domain.chapter.ChapterCandidates
import reikai.domain.chapter.ChapterCoverage
import reikai.domain.chapter.ChapterMatch
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.chapterCopySets
import reikai.domain.chapter.chapterCoverage
import reikai.domain.chapter.trackingNumbers
import reikai.domain.library.StoredType
import reikai.domain.merge.MergedChapterOrder
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl

/** A real pre-upgrade database with both formats present, including cached rows and live history. */
@RunWith(Parameterized::class)
class ChapterMatchDeviceTest(private val type: StoredType) {
    @get:Rule
    val sandbox = TemporaryFolder(cache)

    private val file get() = sandbox.root.resolve("match.db")
    private val manga = type == StoredType.MANGA
    private val prefix = if (manga) "manga" else "novel"
    private val group = if (manga) 1L else 2L
    private val units = if (manga) "merged_chapter_unit" else "merged_novel_chapter_unit"
    private val table = if (manga) "chapter" else "novel_chapters"
    private val revision = "SELECT revision FROM merged_match_revision WHERE group_id = $group"

    @Before
    fun prepare() {
        seed.copyTo(file)
    }

    @Test
    fun interruptedUpgradeRollsBackTheCacheAndLeavesReadingIntact() = runBlocking {
        withTimeout(60_000) {
            // Interrupt the rebuild after both unit tables and the old ranking have been cleared.
            file.connection().use {
                it.execSQL(
                    "CREATE TRIGGER stop_rebuild BEFORE INSERT ON merged_group_pending " +
                        "WHEN new.group_id = $group BEGIN SELECT RAISE(ABORT, 'interrupt rebuild'); END",
                )
            }
            assertTrue(runCatching { upgrade() }.isFailure)
            file.connection().use {
                it.checkDatabase(BASELINE)
                assertEquals(0L, it.number("SELECT count(*) FROM sqlite_master WHERE name = 'merged_match_revision'"))
                assertEquals(1L, it.number("SELECT count(*) FROM $units WHERE group_id = $group"))
                assertEquals(2L, it.number("SELECT count(*) FROM merged_group_ranking"))
                assertEquals(0L, it.number("SELECT count(*) FROM merged_group_pending"))
                it.assertReading()
                it.execSQL("DROP TRIGGER stop_rebuild")
            }

            upgrade()
            file.connection().use {
                it.checkDatabase(Database.Schema.version)
                assertEquals(0L, it.number("SELECT count(*) FROM $units"))
                assertEquals(0L, it.number("SELECT count(*) FROM merged_member_count"))
                assertEquals(0L, it.number("SELECT count(*) FROM merged_group_ranking"))
                assertEquals(2L, it.number("SELECT count(*) FROM merged_group_pending WHERE claimed = 0"))
                it.assertReading()
            }
        }
    }

    private fun SQLiteConnection.assertReading() {
        val state = if (manga) {
            "user_read = 1 AND user_bookmark = 1 AND user_last_page_read = 17"
        } else {
            "read = 1 AND bookmark = 1 AND last_text_progress = 1700"
        }
        assertEquals(1L, number("SELECT count(*) FROM $table WHERE rowid = 1 AND $state"))
        val history = if (manga) "history" else "novel_history"
        assertEquals(1L, number("SELECT count(*) FROM $history WHERE chapter_id = 1"))
        assertEquals(1L, number("SELECT count(*) FROM $table WHERE rowid = 2"))
    }

    @Test
    fun ordinaryReadingIsQuietAndAConcurrentLabelChangeSurvivesTheClaim() = trial {
        val initial = file.connection().use { it.number(revision) }
        file.connection().use { db ->
            db.execSQL("DELETE FROM merged_group_pending")
            val flags = if (manga) "user_read = 0, user_bookmark = 0" else "read = 0, bookmark = 0"
            db.execSQL("UPDATE $table SET $flags WHERE rowid = 1")
            db.execSQL("UPDATE ${prefix}_release_facts SET volume = volume WHERE chapter_id = 3")
            assertEquals(initial, db.number(revision))
            assertEquals(0L, db.number("SELECT count(*) FROM merged_group_pending"))

            db.execSQL("UPDATE ${prefix}_release_facts SET language = 'fr' WHERE chapter_id = 3")
            assertEquals(initial + 1, db.number(revision))
            assertEquals(1L, db.number("SELECT count(*) FROM merged_group_pending"))
            db.execSQL("UPDATE merged_group_pending SET claimed = 1 WHERE group_id = $group")
            db.execSQL("UPDATE ${prefix}_release_facts SET exact_number = '5a' WHERE chapter_id = 3")
            db.execSQL("DELETE FROM merged_group_pending WHERE claimed = 1")
        }
        file.connection().use {
            assertEquals(initial + 2, it.number(revision))
            assertEquals(group, it.number("SELECT group_id FROM merged_group_pending WHERE claimed = 0"))
            assertEquals(1L, it.number("SELECT count(*) FROM merged_group_pending"))
            it.checkDatabase(Database.Schema.version)
        }
    }

    @Test
    fun allCandidatesDecideBeforeHidingOneVolumeInEitherOrder() = trial {
        val rows = chapters()
        // 1.5a and 1.5b share a sort key. The bare 5 is ambiguous even with volume 2 hidden.
        val expected = setOf(setOf(1L), setOf(2L), setOf(3L, 6L), setOf(4L))
        assertEquals(expected, rows.visibleWithoutSecondVolume())
        assertEquals(expected, rows.reversed().visibleWithoutSecondVolume())
        assertEquals(expected, (rows.drop(3) + rows.take(3)).visibleWithoutSecondVolume())
    }

    @Test
    fun aRepeatedChapterNumberCannotPickItsOwnVolume() = trial {
        val rows = chapters().filter { it.id in 3L..5L }.map { row ->
            val name = when (row.id) {
                3L -> "02 - Ch. 5"
                4L -> "5 Chapter 5"
                else -> "05 - Ch. 5"
            }
            row.copy(name = name, match = row.match.copy(volume = null))
        }
        assertEquals(3, rows.groups().size)
        assertEquals(3, rows.reversed().groups().size)
    }

    @Test
    fun reversingALinkAfterRestartRespectsUndoWithoutChangingTheFirstMove() = trial {
        val recovery = withDatabase { db ->
            val ledger = ReleaseLedger(db)
            ledger.atomic {
                val first = ledger.rows(type, 1).single { it.id == 1L }
                ledger.link(type, first, "/changed", null, "one", 100, false, false, null)
            }
        }
        withDatabase { db ->
            val ledger = ReleaseLedger(db)
            ledger.atomic {
                val rows = ledger.rows(type, 1)
                assertEquals("/1", ledger.formerLinks(type, 1, rows)[1L])
                val moved = rows.single { it.id == 1L }
                ledger.link(type, moved, "/1", null, "two", 200, false, false, null)
            }
        }
        withDatabase { db ->
            val ledger = ReleaseLedger(db)
            ledger.atomic {
                val row = ledger.rows(type, 1).single { it.id == 1L }
                val record = checkNotNull(ledger.record(recovery))
                ledger.undo(type, row, record, null)
                ledger.forget(recovery, record.sequence)
            }
        }
        withDatabase { db ->
            val ledger = ReleaseLedger(db)
            val rows = ledger.rows(type, 1)
            assertNull(ledger.formerLinks(type, 1, rows)[1L])
            assertEquals("one", ledger.record(recovery)?.batch)
            assertEquals("/changed", rows.single { it.id == 1L }.url)
        }
    }

    @Test
    fun aDisputeSurvivesRestartButCannotAuthorizeAnotherReturnAfterUndo() = trial {
        val key = withDatabase { db ->
            val ledger = ReleaseLedger(db)
            ledger.atomic {
                val original = ledger.rows(type, 1).single { it.id == 1L }
                val id = ledger.retain(type, original, 100, confirm = false)
                ledger.recordDispute(id, original, 100, "Volume 2 Chapter 5", 5.0)
                id
            }
        }
        withDatabase { db ->
            val ledger = ReleaseLedger(db)
            ledger.atomic {
                val saved = ledger.rows(type, 1).single { it.id == 1L }
                assertEquals("Volume 2 Chapter 5", saved.disputedName)
                assertEquals(5.0, saved.disputedNumber)
                ledger.link(type, saved, saved.url, null, "batch", 200, false, false, null)
            }
        }
        withDatabase { db ->
            val ledger = ReleaseLedger(db)
            ledger.atomic {
                val live = ledger.rows(type, 1).single { it.id == 1L }
                assertNull(live.since)
                assertNull(live.disputedName)
                ledger.undo(type, live, checkNotNull(ledger.record(key)), null)
            }
        }
        withDatabase { db ->
            val restored = ReleaseLedger(db).rows(type, 1).single { it.id == 1L }
            assertNull(restored.disputedName)
            assertNull(restored.confirmed)
            assertEquals(100L, restored.since)
            assertTrue(restored.read && restored.bookmark && restored.visits > 0)
            assertEquals(if (manga) 17L else 1700L, restored.progress)
        }
    }

    @Test
    fun splitCoverageAndUndoSurviveClosingTheDatabase() = trial {
        val part = ChapterCoverage(5, 5, 1, 2)
        val initial = file.connection().use { it.number(revision) }
        file.connection().use { it.execSQL("DELETE FROM merged_group_pending") }
        val edited = withEditor { marks ->
            val before = checkNotNull(marks.coverage(type, 1, 6, "/6"))
            val after = checkNotNull(marks.setCoverage(before, part))
            assertNull(marks.setCoverage(before, ChapterCoverage(5, 6, 1, 1)))
            after
        }
        val rows = chapters()
        assertEquals(part, chapterCoverage(rows.single { it.id == 6L }.match.coverage))
        assertEquals(6, rows.groups().size)
        file.connection().use {
            assertEquals(group, it.number("SELECT group_id FROM merged_group_pending"))
            assertEquals(initial + 1, it.number(revision))
        }
        withEditor { marks -> checkNotNull(marks.setCoverage(edited, null)) }
        assertEquals(5, chapters().groups().size)
        file.connection().use { assertEquals(initial + 2, it.number(revision)) }
    }

    @Test
    fun aMissingFileKeepsItsPartAndThenItsExplicitResetAfterMoving() = trial {
        val part = ChapterCoverage(5, 5, 2, 3)
        val original = withEditor { marks ->
            val before = checkNotNull(marks.coverage(type, 1, 6, "/6"))
            checkNotNull(marks.setCoverage(before, part))
        }
        val key = withDatabase { db ->
            val ledger = ReleaseLedger(db)
            val _ = if (manga) ledger.queries.trackManga(1, 6) else ledger.queries.trackNovel(1, 6)
            checkNotNull(ledger.rows(type, 1).single { it.id == 6L }.key)
        }
        val saved = removeAndMove(6, "/6", "/moved")
        assertEquals(key, saved.releaseKey)
        assertEquals(part.encoded, saved.coverage?.value)
        reimport(7, "/moved")
        val reset = withEditor { marks ->
            val returned = checkNotNull(marks.coverage(type, 1, 7, "/moved"))
            assertEquals(part, returned.coverage)
            assertEquals(original.revision, returned.revision)
            checkNotNull(marks.setCoverage(returned, null))
        }
        val absent = removeAndMove(7, "/moved", "/again")
        assertEquals(key, absent.releaseKey)
        assertTrue(absent.coverage?.cleared == true)
        withDatabase { db ->
            val old = saved.copy(url = "/again")
            ChapterTombstoneRepositoryImpl(db).restore(type, 1, listOf(old), emptyList())
        }
        reimport(8, "/again")
        withDatabase { db ->
            assertEquals(key, ReleaseLedger(db).rows(type, 1).single { it.id == 8L }.key)
        }
        withEditor { marks ->
            val returned = checkNotNull(marks.coverage(type, 1, 8, "/again"))
            assertNull(returned.coverage)
            assertEquals(reset.origin, returned.origin)
            assertEquals(reset.revision, returned.revision)
        }
    }

    private suspend fun removeAndMove(id: Long, from: String, to: String) = withDatabase { db ->
        val saved = ChapterTombstoneRepositoryImpl(db)
        val _ = saved.capturing(type, 1, listOf(id), emptyList()) {
            if (manga) db.chapterQueries.removeChaptersWithIds(listOf(id)) else db.novel_chaptersQueries.delete(id)
        }
        saved.move(type, 1, from, 1, to)
        saved.getByOwners(type, listOf(1L)).getValue(1L).single().also { assertEquals(to, it.url) }
    }

    private suspend fun reimport(id: Long, url: String) {
        file.connection().use { db ->
            db.execSQL(
                if (manga) {
                    "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_chapter_number, remote_order, " +
                        "remote_memo, user_read, user_bookmark, user_last_page_read, state_date_fetch) " +
                        "VALUES ($id, 1, '$url', 'Chapter 5', 5, 6, X'7B7D', 0, 0, 0, 0)"
                } else {
                    "INSERT INTO novel_chapters(_id, novel_id, url, name, chapter_number, source_order, read, " +
                        "bookmark, last_text_progress, date_fetch) VALUES ($id, 1, '$url', 'Chapter 5', 5, 6, 0, 0, 0, 0)"
                },
            )
        }
        withDatabase { db ->
            val saved = ChapterTombstoneRepositoryImpl(db)
            saved.settle(type, 1, listOf(url))
            assertTrue(saved.byOwner(type, 1).isEmpty())
        }
    }

    private suspend fun <T> withEditor(block: suspend (ChapterCopyMarkRepositoryImpl) -> T) =
        withDatabase { database ->
            coroutineScope {
                try {
                    block(ChapterCopyMarkRepositoryImpl(database, this))
                } finally {
                    coroutineContext.cancelChildren()
                }
            }
        }

    @Test
    fun aProvenanceStorageFailureRollsBackAndRetryPreservesBothLibraries() = runBlocking {
        withTimeout(60_000) {
            file.connection().use {
                it.execSQL("CREATE TABLE novel_imported_decision(collision INTEGER)")
            }
            assertTrue(runCatching { upgrade() }.isFailure)
            file.connection().use {
                it.checkDatabase(BASELINE)
                it.assertReading()
                assertEquals(0L, it.number("SELECT count(*) FROM sqlite_master WHERE name = 'manga_imported_decision'"))
                it.execSQL("DROP TABLE novel_imported_decision")
            }
            upgrade()
            file.connection().use {
                it.checkDatabase(Database.Schema.version)
                it.assertReading()
                assertEquals(0L, it.number("SELECT count(*) FROM ${prefix}_imported_decision"))
            }
        }
    }

    @Test
    fun aKeyStorageFailureRollsBackAndRetryPreservesBothLibraries() = runBlocking {
        withTimeout(60_000) {
            file.connection().use {
                it.execSQL("CREATE TABLE novel_chapter_tombstone_key(collision INTEGER)")
            }
            assertTrue(runCatching { upgrade() }.isFailure)
            file.connection().use {
                it.checkDatabase(BASELINE)
                it.assertReading()
                assertEquals(
                    0L,
                    it.number("SELECT count(*) FROM sqlite_master WHERE name = 'manga_chapter_tombstone_key'"),
                )
                it.execSQL("DROP TABLE novel_chapter_tombstone_key")
            }
            upgrade()
            file.connection().use {
                it.checkDatabase(Database.Schema.version)
                it.assertReading()
                assertEquals(0L, it.number("SELECT count(*) FROM ${prefix}_chapter_tombstone_key"))
            }
        }
    }

    @Test
    fun retainedLinksSurviveAFailedIndexUpgradeAndRetry() = runBlocking {
        withTimeout(60_000) {
            val storage = object : SqlSchema<QueryResult.AsyncValue<Unit>> by Database.Schema {
                override val version = 94L
            }
            val driver = DatabaseBindings.upgradeDriver(file, storage)
            try {
                driver.executeQuery(null, "SELECT 1", { QueryResult.Value(Unit) }, 0).await()
            } finally {
                driver.close()
            }
            file.connection().use {
                it.checkDatabase(storage.version)
                it.execSQL("INSERT INTO ${prefix}_release_reference VALUES (1, 'key')")
                it.execSQL("INSERT INTO ${prefix}_release_alias VALUES (1, '/former')")
                it.execSQL("INSERT INTO chapter_recovery(id, ${prefix}_key) VALUES (1, 'key')")
                it.execSQL(
                    "INSERT INTO chapter_relink (recovery_id, sequence, batch, owner_id, old_address, " +
                        "new_address, state_version, old_state, expected_state) " +
                        "VALUES (1, 1, 'batch', 1, '/former', '/1', 1, X'0102', X'0304')",
                )
                it.execSQL("CREATE TABLE translation_file_address_index(collision INTEGER)")
            }
            assertTrue(runCatching { upgrade(storage.version) }.isFailure)
            file.connection().use {
                it.checkDatabase(storage.version)
                assertEquals(
                    0L,
                    it.number("SELECT count(*) FROM sqlite_master WHERE name = 'manga_character_entry_index'"),
                )
                it.execSQL("DROP TABLE translation_file_address_index")
            }
            upgrade(storage.version)
            file.connection().use {
                it.checkDatabase(Database.Schema.version)
                it.assertReading()
                assertEquals(1L, it.number("SELECT count(*) FROM ${prefix}_release_alias WHERE address = '/former'"))
                assertEquals(
                    1L,
                    it.number(
                        "SELECT count(*) FROM chapter_relink WHERE old_state = X'0102' AND expected_state = X'0304'",
                    ),
                )
            }
        }
    }

    @Test
    fun aFailedLocalCoverageUpgradeRestoresThePreviousVersion() = runBlocking {
        withTimeout(60_000) {
            // A late collision must roll back both the earlier table and the cache reset.
            file.connection().use {
                it.execSQL("CREATE TABLE novel_chapter_tombstone_coverage(collision INTEGER)")
            }
            assertTrue(runCatching { upgrade() }.isFailure)
            file.connection().use {
                it.checkDatabase(BASELINE)
                val name = "manga_chapter_tombstone_coverage"
                assertEquals(0L, it.number("SELECT count(*) FROM sqlite_master WHERE name = '$name'"))
                assertEquals(1L, it.number("SELECT count(*) FROM $units WHERE group_id = $group"))
                it.assertReading()
                it.execSQL("DROP TABLE novel_chapter_tombstone_coverage")
            }
            upgrade()
            file.connection().use {
                it.checkDatabase(Database.Schema.version)
                it.assertReading()
            }
        }
    }

    @Test
    fun restoredPrefixDoesNotEraseTheWrittenSuffix() = trial {
        file.connection().use {
            val name = if (manga) "remote_name" else "name"
            it.execSQL("UPDATE $table SET $name = 'Chapter 1.5a' WHERE rowid = 1")
            it.execSQL("UPDATE $table SET $name = 'Chapter 1.5b' WHERE rowid = 2")
            it.execSQL("UPDATE ${prefix}_release_facts SET exact_number = '1.5' WHERE chapter_id IN (1, 2)")
        }
        val labels = chapters().filter { it.id <= 2 }
        assertEquals(2, labels.groups().size)
        assertEquals(listOf(-1.0, -1.0), labels.trackingNumbers(Row::name, Row::number, Row::match) { true })
    }

    @Test
    fun differentLanguagesDoNotAcquireTheOthersReadFlag() = trial {
        file.connection().use {
            it.execSQL("UPDATE ${prefix}_release_facts SET language = 'fr' WHERE chapter_id = 6")
        }
        val copies = chapters().filter { it.id == 3L || it.id == 6L }
        assertEquals(2, copies.groups().size)
        val marks = copies.chapterCopySets(
            Row::number,
            Row::name,
            { null },
            { 1L },
            { CopyMark.Group(17) },
            Row::match,
        )
        assertEquals(1, marks.size)
    }

    @Test
    fun mixedPartsReportOnlyOnCompletionAndNeverAcrossLanguages() = trial {
        val rows = chapters().filter { it.id == 3L || it.id == 6L }.sortedBy { it.id }
        val parts = rows.mapIndexed { index, row ->
            row.copy(match = row.match.copy(coverage = "5:5:${index + 1}:2"))
        }
        assertEquals(listOf(-1.0, -1.0), parts.trackingNumbers(Row::name, Row::number, Row::match) { it.id == 3L })
        assertEquals(listOf(5.0, 5.0), parts.trackingNumbers(Row::name, Row::number, Row::match) { true })
        val mixed = parts.mapIndexed { index, row ->
            if (index == 0) row.copy(match = row.match.copy(language = "de")) else row
        }
        assertEquals(listOf(-1.0, -1.0), mixed.trackingNumbers(Row::name, Row::number, Row::match) { true })
    }

    @Test
    fun aRepeatedNumberDoesNotTriggerPairwiseRechecks() = trial {
        val rows = List(10_000) {
            Row(it.toLong(), "Vol. ${it + 1} Chapter 1", 1.0, ChapterMatch(language = "en"))
        }
        val start = System.nanoTime()
        val candidates = ChapterCandidates(rows, Row::number, Row::name, Row::match)
        var checks = 0
        val order = MergedChapterOrder<Row>(
            candidates = candidates,
            markOf = {
                checks++
                null
            },
        ) { it.number }
        rows.chunked(2000).forEach { source ->
            order.startSource(source)
            for (chapter in source) {
                val existing = order.positionOf(chapter)
                if (existing < 0) order.place(chapter) else order.followTo(existing, chapter)
            }
        }
        assertEquals(rows.size, order.result().merged.size)
        assertTrue("Checked marks $checks times for ${rows.size} releases", checks <= rows.size * 6)
        Log.i("ChapterMatchTrial", "$type repeated 10000 releases in ${(System.nanoTime() - start) / 1_000_000} ms")
    }

    @Test
    fun tenThousandReleasesKeepOnePairPerNumber() = trial {
        file.connection().use { db ->
            val columns = if (manga) {
                "id, manga_id, remote_url, remote_name, remote_chapter_number, remote_order, " +
                    "user_read, user_bookmark, state_date_fetch, remote_memo, user_last_page_read"
            } else {
                "_id, novel_id, url, name, chapter_number, source_order, read, bookmark, date_fetch"
            }
            val extra = if (manga) ", X'7B7D', 0" else ""
            db.execSQL(
                "WITH RECURSIVE releases(i) AS (VALUES(0) UNION ALL SELECT i + 1 FROM releases WHERE i < 9999) " +
                    "INSERT INTO $table($columns) SELECT i+100, 1, '/large/' || i, 'Chapter ' || (100+i/2), " +
                    "100+i/2, i+100, 0, 0, 0$extra FROM releases",
            )
        }
        val rows = chapters().filter { it.id >= 100 }
        assertEquals(10_000, rows.size)
        val start = System.nanoTime()
        val groups = rows.groups()
        val elapsed = System.nanoTime() - start
        Log.i("ChapterMatchTrial", "$type 10000 releases grouped in ${elapsed / 1_000_000} ms")
        assertEquals(5_000, groups.size)
        assertTrue(groups.all { it.size == 2 && it.first().number == it.last().number })
    }

    private data class Row(val id: Long, val name: String, val number: Double, val match: ChapterMatch)

    private fun List<Row>.groups() = chapterCopySets(
        numberOf = { it.number },
        nameOf = { it.name },
        originOf = { null },
        ownerOf = { 1L },
        markOf = { null },
        matchOf = { it.match },
    )

    private fun List<Row>.visibleWithoutSecondVolume() = groups()
        .mapNotNull { group ->
            group.filterNot { it.match.volume == "2" }.map { it.id }.toSet().takeIf { it.isNotEmpty() }
        }
        .toSet()

    private suspend fun chapters() = withDatabase { db ->
        when (type) {
            StoredType.MANGA -> ChapterRepositoryImpl(db).getChapterByMangaId(1)
                .map { Row(it.id, it.name, it.chapterNumber, it.match) }
            StoredType.NOVELS -> NovelChapterRepositoryImpl(db).getByNovelId(1)
                .map { Row(it.id, it.name, it.chapterNumber, it.match) }
        }
    }

    private suspend fun <T> withDatabase(block: suspend (Database) -> T): T {
        val driver = DatabaseBindings.upgradeDriver(file, Database.Schema)
        try {
            return block(DatabaseBindings.providesDatabase(driver))
        } finally {
            driver.close()
        }
    }

    private suspend fun upgrade(from: Long = BASELINE) {
        file.connection().use { upgradeDatabase(file, it, from, it.number("PRAGMA data_version")) }
    }

    private fun trial(block: suspend () -> Unit) = runBlocking {
        withTimeout(120_000) {
            upgrade()
            file.connection().use { it.addLabels() }
            block()
        }
    }

    companion object {
        private const val BASELINE = 90L
        private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
        private val cache get() = instrumentation.targetContext.cacheDir

        @ClassRule
        @JvmField
        val fixtures = TemporaryFolder(cache)

        private val seed get() = fixtures.root.resolve("match-seed.db")

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun types(): List<StoredType> = StoredType.entries

        @BeforeClass
        @JvmStatic
        fun prepareSeed() = runBlocking {
            withTimeout(60_000) {
                instrumentation.context.assets.open("43.db").use { source ->
                    seed.outputStream().use { output -> source.copyTo(output) }
                }
                seed.connection().use { it.execSQL("PRAGMA user_version = 43") }
                val baseline = object : SqlSchema<QueryResult.AsyncValue<Unit>> by Database.Schema {
                    override val version = BASELINE
                }
                val driver = DatabaseBindings.upgradeDriver(seed, baseline)
                try {
                    driver.executeQuery(null, "SELECT 1", { QueryResult.Value(Unit) }, 0).await()
                } finally {
                    driver.close()
                }
                seed.connection().use {
                    it.execSQL("PRAGMA foreign_keys = ON")
                    it.seedBothFormats()
                    it.checkDatabase(BASELINE)
                    check(it.number("PRAGMA wal_checkpoint(TRUNCATE)") == 0L)
                }
            }
        }

        // The public nightly had no exact-label storage. Populate it only on the upgraded database.
        private fun SQLiteConnection.addLabels() {
            execSQL(
                "INSERT INTO manga_release_facts(chapter_id, volume, exact_number, language) VALUES " +
                    "(1, NULL, '1.5a', 'en'), (2, NULL, '1.5b', 'en'), (3, '1', '5', 'en'), " +
                    "(4, NULL, '5', 'en'), (5, '2', '5', 'en'), (6, '1', '5', 'en')",
            )
            execSQL(
                "INSERT INTO novel_release_facts(chapter_id, volume, exact_number, language) " +
                    "SELECT chapter_id, volume, exact_number, language FROM manga_release_facts",
            )
            assertEquals(1L, number("SELECT count(*) FROM manga_release_facts WHERE exact_number = '1.5b'"))
            assertEquals(1L, number("SELECT count(*) FROM novel_release_facts WHERE exact_number = '1.5b'"))
        }

        private fun SQLiteConnection.seedBothFormats() {
            execSQL(
                "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, remote_update_strategy, " +
                    "remote_memo, user_notes, user_reader_flags, user_chapter_flags, state_chapter_fetch_interval, " +
                    "state_initialized) VALUES (1, 1, '/m', 'Book', 0, 0, X'7B7D', '', 0, 0, 1, 1)",
            )
            execSQL(
                "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags) " +
                    "VALUES (1, 'local', '/n', 'Book', 0, 1, 0)",
            )
            execSQL(
                "WITH inputs(i, n) AS (VALUES (1, 1.5), (2, 1.5), (3, 5), (4, 5), (5, 5), (6, 5)) " +
                    "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_chapter_number, remote_order, " +
                    "remote_memo, user_read, user_bookmark, user_last_page_read, state_date_fetch) " +
                    "SELECT i, 1, '/' || i, 'Chapter ' || n, n, i, X'7B7D', i=1, i=1, 17*(i=1), 0 FROM inputs",
            )
            execSQL(
                "INSERT INTO novel_chapters(_id, novel_id, url, name, chapter_number, source_order, read, bookmark, " +
                    "last_text_progress, date_fetch) SELECT id, 1, remote_url, remote_name, remote_chapter_number, " +
                    "remote_order, user_read, user_bookmark, 100*user_last_page_read, 0 FROM chapter",
            )
            execSQL("INSERT INTO history(manga_id, chapter_id, read_at, read_duration) VALUES (1, 1, 500, 60)")
            execSQL("INSERT INTO novel_history(chapter_id, last_read, time_read) VALUES (1, 500, 60)")
            execSQL("INSERT INTO merge_group(_id, content_type) VALUES (1, 0), (2, 1)")
            execSQL("INSERT INTO merge_group_manga(group_id, manga_id) VALUES (1, 1)")
            execSQL("INSERT INTO merge_group_novel(group_id, novel_id) VALUES (2, 1)")
            execSQL("INSERT INTO merged_group_ranking(group_id, ranking) VALUES (1, 'old'), (2, 'old')")
            execSQL("INSERT INTO merged_member_count(manga_id, group_id, recognized_count) VALUES (1, 1, 2)")
            execSQL(
                "INSERT INTO merged_chapter_unit(chapter_id, group_id, unit, copy_order, derived_number) " +
                    "VALUES (1, 1, 0, 0, 1.5)",
            )
            execSQL(
                "INSERT INTO merged_novel_chapter_unit(chapter_id, group_id, unit, copy_order, derived_name, " +
                    "derived_number) VALUES (1, 2, 0, 0, 'Chapter 1.5', 1.5)",
            )
            execSQL("DELETE FROM merged_group_pending")
        }
    }
}
