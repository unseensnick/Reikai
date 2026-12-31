package reikai.data.backup

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import androidx.test.platform.app.InstrumentationRegistry
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlSchema
import com.hippo.unifile.UniFile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import reikai.data.MAX_SQL_IDS_PER_QUERY
import reikai.data.chapter.ChapterFiles
import reikai.data.chapter.FileBinding
import reikai.data.chapter.ReleaseLedger
import reikai.data.chapter.ReleaseTransfers
import reikai.data.chapter.UnavailableChapter
import reikai.data.chapter.UnavailableChapters
import reikai.data.chapter.binding
import reikai.data.recovery.checkDatabase
import reikai.data.recovery.connection
import reikai.data.recovery.number
import reikai.data.recovery.upgradeDatabase
import reikai.domain.backup.ReleaseActivity
import reikai.domain.backup.ReleaseDecision
import reikai.domain.backup.ReleaseInfo
import reikai.domain.backup.ReleaseInput
import reikai.domain.backup.ReleaseLabel
import reikai.domain.backup.ReleaseSession
import reikai.domain.backup.RestoredChapterState
import reikai.domain.library.StoredType
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(Parameterized::class)
class ReleaseBackupDeviceTest(private val type: StoredType) {

    @get:Rule
    val sandbox = TemporaryFolder(cache)

    private val file get() = sandbox.root.resolve("releases.db")
    private val prefix = if (type == StoredType.MANGA) "manga" else "novel"
    private val listened = if (type == StoredType.MANGA) 0L else 17L
    private val owners = listOf(1L)

    @Before
    fun seedLibrary() {
        seed.copyTo(file)
        file.connection().use {
            when (type) {
                StoredType.MANGA -> it.seedManga()
                StoredType.NOVELS -> it.seedNovel()
            }
            it.checkDatabase(BASELINE)
        }
    }

    @Test
    fun undoTargetStaysLocalAndDoesNotHideGenuineUnavailableChapters() {
        file.connection().use { db ->
            when (type) {
                StoredType.MANGA -> db.execSQL(
                    "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_chapter_number, " +
                        "remote_order, remote_memo, user_read, user_bookmark, user_last_page_read, state_date_fetch) " +
                        "VALUES (40, 1, '/new', 'Plain', 3, 5, X'7B7D', 0, 0, 0, 0)",
                )
                StoredType.NOVELS -> db.execSQL(
                    "INSERT INTO novel_chapters(_id, novel_id, url, name, chapter_number, source_order, " +
                        "read, bookmark, date_fetch, page) VALUES (40, 1, '/new', 'Plain', 3, 5, 0, 0, 0, 'Volume 2')",
                )
            }
        }
        withStore { store, db ->
            val ledger = ReleaseLedger(db)
            ledger.atomic {
                val plain = ledger.rows(type, 1).single { it.id == 30L }
                val _ = ledger.retain(type, plain, 800, confirm = true)
                val rows = ledger.rows(type, 1).associateBy { it.id }
                val _ = ledger.link(
                    type, rows.getValue(30L), "/new", rows.getValue(40L), "manual", 900, false, false, null,
                )
            }
            assertEquals(listOf(10L), UnavailableChapters(db).observe(type, owners).first().map { it.id })
            store.snapshot(type, owners, withHistory = true) { rows, activity, parked ->
                assertEquals(setOf(40L), parked)
                val portable = rows.getValue(1L).keys - parked
                assertEquals(setOf(10L, 20L, 30L), portable)
                assertEquals(3, activity.getValue(1L).size)
            }
        }
        file.connection().use { db ->
            when (type) {
                StoredType.MANGA -> assertEquals(5L, db.number("SELECT remote_order FROM chapter WHERE id = 30"))
                StoredType.NOVELS -> assertEquals(
                    5L,
                    db.number("SELECT source_order FROM novel_chapters WHERE _id = 30 AND page = 'Volume 2'"),
                )
            }
        }
    }

    @Test
    fun reviewKeepsBothUnavailableCopiesAtAnActiveAddress() = withStore { _, db ->
        file.connection().use {
            when (type) {
                StoredType.MANGA -> it.execSQL(
                    "UPDATE chapter SET remote_url = '/same', unavailable_at = 901, user_bookmark = 1, " +
                        "user_last_page_read = 7, page_count = 80 WHERE id = 30",
                )
                StoredType.NOVELS -> it.execSQL(
                    "UPDATE novel_chapters SET url = '/same', unavailable_at = 901, bookmark = 1, " +
                        "last_text_progress = 7 WHERE _id = 30",
                )
            }
        }
        val review = UnavailableChapters(db)
        val (source, pages) = when (type) {
            StoredType.MANGA -> "1" to 80
            StoredType.NOVELS -> "local" to 0
        }
        val expected = listOf(
            UnavailableChapter(1, 10, "Book", source, "Old", 900, true, false, 0),
            UnavailableChapter(1, 30, "Book", source, "Plain", 901, false, true, 7, pages),
        )
        assertEquals(expected, review.observe(type, null).first().sortedBy { it.id })
        val largeGroup = List(MAX_SQL_IDS_PER_QUERY) { it + 2L } + owners + owners
        assertEquals(expected, review.observe(type, largeGroup).first().sortedBy { it.id })
        assertTrue(review.observe(type, listOf(2L)).first().isEmpty())
        assertTrue(review.observe(type, emptyList()).first().isEmpty())
    }

    @Test
    fun openReviewDropsARemovedCopy() = withStore { _, db ->
        val changes = UnavailableChapters(db).observe(type, owners)
            .onEach { rows ->
                if (rows.isNotEmpty()) {
                    when (type) {
                        StoredType.MANGA -> db.local_moveQueries.deleteMangaChapter(10)
                        StoredType.NOVELS -> db.local_moveQueries.deleteNovelChapter(10)
                    }
                }
            }
            .take(2)
            .toList()
        assertEquals(10L, changes.first().single().id)
        assertTrue(changes.last().isEmpty())
    }

    @Test
    fun aReusedAddressKeepsSeparateReleasesAndActivityAfterUpgrade() = withStore { store, db ->
        val queries = db.release_referenceQueries
        when (type) {
            StoredType.MANGA -> {
                queries.putMangaFacts(10, "V1", "1.5a", "fr", 1.5)
                queries.putMangaAlias(10, "/original")
            }
            StoredType.NOVELS -> {
                queries.putNovelFacts(10, "V1", "1.5a", "fr", 1.5)
                queries.putNovelAlias(10, "/original")
            }
        }
        val releases = store.export(type, owners).getValue(1L)
        val old = releases.getValue(10L)
        val current = releases.getValue(20L)
        val plain = releases.getValue(30L)
        assertEquals("old-key", old.key)
        assertEquals(900L, old.unavailableAt)
        assertEquals("V1", old.volume)
        assertEquals("1.5a", old.number)
        assertEquals("fr", old.language)
        assertEquals(1.5, checkNotNull(old.sourceNumber), 0.0)
        assertEquals(listOf("/original"), old.aliases)
        assertEquals(ReleaseDecision("copy", true, null, "other", 7), old.decisions.single())
        assertTrue(old.unsafe)
        assertNull(current.unavailableAt)
        assertTrue(current.unsafe)
        assertFalse(plain.unsafe)
        assertTrue(current.key.isNotBlank())
        assertTrue(plain.key.isNotBlank())
        assertNotEquals(current.key, plain.key)
        assertEquals(releases, store.export(type, owners).getValue(1L))

        val history = store.activity(type, owners).getValue(1L)
        assertEquals(3, history.size)
        val byKey = history.associateBy { it.key }
        assertEquals(
            ReleaseActivity(old.key, "/same", 500, 60, listened, listOf(ReleaseSession(500, 60)), unsafe = true),
            byKey[old.key],
        )
        assertEquals(ReleaseActivity(current.key, "/same", 1200, 90, unsafe = true), byKey[current.key])
        assertEquals(
            ReleaseActivity(plain.key, "/plain", 1300, 20, label = ReleaseLabel("Plain", 3.0)),
            byKey[plain.key],
        )
    }

    @Test
    fun onlyLocalChangesAdvanceReadAndBookmarkRevisions() = withStore { store, db ->
        val queries = db.release_referenceQueries
        suspend fun setFlags(read: Boolean, bookmark: Boolean) {
            when (type) {
                StoredType.MANGA -> queries.restoreMangaState(read, bookmark, 0, 20)
                StoredType.NOVELS -> queries.restoreNovelState(read, bookmark, 0, 20)
            }
        }
        suspend fun decisions() = store.export(type, owners).getValue(1L).getValue(20L).decisions

        setFlags(read = true, bookmark = false)
        val first = decisions().single()
        assertTrue(first.origin.isNotBlank())
        assertEquals(ReleaseDecision("read", false, "1", first.origin, 1), first)
        setFlags(read = true, bookmark = true)
        setFlags(read = false, bookmark = false)
        val changes = decisions().associateBy { it.field }
        assertEquals(ReleaseDecision("read", false, "0", first.origin, 2), changes["read"])
        assertEquals(ReleaseDecision("bookmark", false, "0", first.origin, 2), changes["bookmark"])

        db.transaction {
            queries.beginRestore()
            setFlags(read = true, bookmark = true)
            queries.endRestore()
        }
        assertEquals(changes, decisions().associateBy { it.field })
        setFlags(read = false, bookmark = true)
        assertEquals(3L, decisions().single { it.field == "read" }.revision)
    }

    @Test
    fun coverageSurvivesReplayAndANewerResetWins() = withStore { store, _ ->
        suspend fun plain() = store.export(type, owners).getValue(1L).getValue(30L)
        val original = plain()
        var conflicts = 0
        suspend fun restore(edit: ReleaseDecision) {
            val info = original.copy(decisions = listOf(edit))
            val input = ReleaseInput("/plain", info, RestoredChapterState(false, false, 0), 3.0, name = "Plain")
            store.restoreReleases(
                type,
                1L,
                listOf(input),
                emptyList(),
                { conflicts += it },
                insertRetained = { _, _ -> error("An active release cannot be inserted as missing") },
            ) { assertTrue(it.safe("/plain")) }
        }

        val part = ReleaseDecision("coverage", false, "3:3:1:2", "device", 1)
        restore(part)
        restore(part)
        assertEquals(part, plain().decisions.single())
        val reset = part.copy(cleared = true, value = null, revision = 2)
        restore(reset)
        restore(part)
        assertEquals(0, conflicts)
        restore(part.copy(value = "3:3:9:2", revision = 3))
        restore(part.copy(origin = "another-device", revision = 4))
        assertEquals(2, conflicts)
        assertEquals(reset, plain().decisions.single())
    }

    @Test
    fun aRetriedRestoreDoesNotReplaySessionsOrAttachOldTimeToTheCurrentChapter() = withStore { store, _ ->
        val old = store.export(type, owners).getValue(1L).getValue(10L)
        val input = ReleaseInput("/same", old, RestoredChapterState(true, true, 6), 1.5)
        val log = ReleaseActivity("old-key", "/same", 700, 80, listened, listOf(ReleaseSession(700, 20)))
        suspend fun restore() = store.restoreReleases(
            type,
            1L,
            listOf(input),
            listOf(log),
            { error("Unexpected conflict") },
            insertRetained = { _, _ -> error("Release already exists") },
        ) {
            assertTrue(it.active.isEmpty())
            assertFalse(it.legacyActivity("/same"))
        }

        restore()
        val first = store.activity(type, owners)
        restore()
        assertEquals(first, store.activity(type, owners))
        val history = first.getValue(1L)
        assertEquals(2, history.single { it.key == "old-key" }.sessions.size)
        assertEquals(80L, history.single { it.key == "old-key" }.duration)
        assertEquals(90L, history.single { it.url == "/same" && it.key != "old-key" }.duration)
    }

    @Test
    fun historyFromAnotherDeviceMustProveTheReleaseAndRespectMoves() = withStore { store, _ ->
        var conflicts = 0
        suspend fun restore(vararg records: ReleaseActivity) = store.restoreReleases(
            type,
            1L,
            emptyList(),
            records.toList(),
            { conflicts += it },
            insertRetained = { _, _ -> error("History cannot create a chapter") },
        ) { assertTrue(it.active.isEmpty()) }

        val other = "r:0123456789abcdef0123456789abcdef"
        val incoming = ReleaseActivity(other, "/plain", 1500, 90, label = ReleaseLabel("Plain", 3.0))
        restore(incoming.copy(label = ReleaseLabel("Other", 2.0)))
        assertEquals(1, conflicts)
        suspend fun plain() = store.activity(type, owners).getValue(1L).single { it.url == "/plain" }
        val local = plain()
        assertNotEquals(other, local.key)
        assertEquals(20L, local.duration)
        restore(incoming)
        assertEquals(local.key, plain().key)
        assertEquals(90L, plain().duration)
        restore(
            local.copy(url = "/former", readAt = 1800, duration = 120),
            incoming.copy(readAt = 2100, duration = 150),
        )
        assertEquals(2, conflicts)
        assertEquals(120L, plain().duration)
    }

    @Test
    fun aLegacyCollisionIsReportedOnlyOnCommit() = withStore { store, db ->
        var conflicts = 0
        val input = ReleaseInput("/same", ReleaseInfo(), RestoredChapterState(true, true, 10), 1.5)
        suspend fun restore() = store.restoreReleases(
            type,
            1L,
            listOf(input),
            emptyList(),
            { conflicts += it },
            insertRetained = { _, _ -> error("No release key") },
        ) {
            assertTrue(it.active.isEmpty())
            assertFalse(it.safe("/same"))
        }
        db.transaction {
            restore()
            rollback()
        }
        assertEquals(0, conflicts)
        restore()
        assertEquals(1, conflicts)
    }

    @Test
    fun aFailedUpgradeRestoresThePublishedLibraryBeforeRetry() = runBlocking {
        withTimeout(60_000) {
            for (table in listOf("${prefix}_release_alias", "chapter_transfer")) {
                file.connection().use { it.execSQL("CREATE TABLE $table(blocker TEXT)") }
                assertTrue(runCatching { upgrade() }.isFailure)
                file.connection().use {
                    it.checkDatabase(BASELINE)
                    it.assertOriginalReading()
                    val tables = "SELECT count(*) FROM sqlite_master " +
                        "WHERE name IN ('release_writer', 'chapter_recovery')"
                    assertEquals(0L, it.number(tables))
                    it.execSQL("DROP TABLE $table")
                }
            }
            upgrade()
        }
    }

    private fun SQLiteConnection.assertOriginalReading() {
        val history = if (type == StoredType.MANGA) "history" else "novel_history"
        val duration = if (type == StoredType.MANGA) "read_duration" else "time_read"
        val sessions = if (type == StoredType.MANGA) "reading_session" else "novel_reading_session"
        assertEquals(60L, number("SELECT $duration FROM $history WHERE chapter_id = 10"))
        assertEquals(60L, number("SELECT duration FROM $sessions WHERE chapter_id = 10"))
        if (type == StoredType.NOVELS) {
            assertEquals(17L, number("SELECT listened_ms FROM novel_chapter_words WHERE chapter_id = 10"))
        }
    }

    private fun SQLiteConnection.reject(sql: String) {
        val failure = runCatching { execSQL(sql) }.exceptionOrNull()
        assertTrue("Expected SQL rejection for $sql, got $failure", failure is android.database.SQLException)
    }

    private fun SQLiteConnection.trackRelease() {
        execSQL("PRAGMA foreign_keys = ON")
        execSQL("INSERT INTO chapter_recovery(id, ${prefix}_key) VALUES (7, 'old-key')")
    }

    @Test
    fun aRestoredTimestampIsNotConfirmationAndReturningCancelsConfirmation() = runBlocking {
        upgrade()
        file.connection().use { db ->
            db.trackRelease()
            val table = when (type) {
                StoredType.MANGA -> "chapter"
                StoredType.NOVELS -> "novel_chapters"
            }
            assertEquals(0L, db.number("SELECT count(*) FROM confirmed_removal"))
            db.reject("INSERT INTO chapter_recovery DEFAULT VALUES")
            db.reject("INSERT INTO chapter_recovery(${prefix}_key) VALUES ('old-key')")
            db.reject("INSERT INTO confirmed_removal VALUES (7, 2, '/same', 900)")
            db.reject("INSERT INTO confirmed_removal VALUES (7, 1, '/same', 901)")
            db.reject("INSERT INTO confirmed_removal VALUES (7, 1, '/other', 900)")
            db.execSQL("INSERT INTO confirmed_removal VALUES (7, 1, '/same', 900)")
            db.reject("UPDATE confirmed_removal SET owner_id = 2")
            db.execSQL("UPDATE $table SET unavailable_at = 902 WHERE rowid = 20")
            db.execSQL("UPDATE $table SET unavailable_at = NULL WHERE rowid = 10")
            db.reject("INSERT INTO confirmed_removal VALUES (7, 1, '/same', 900)")
            db.execSQL("UPDATE $table SET unavailable_at = 900 WHERE rowid = 10")
            assertEquals(0L, db.number("SELECT count(*) FROM confirmed_removal"))
            db.execSQL("DELETE FROM $table WHERE rowid = 10")
            assertEquals(0L, db.number("SELECT count(*) FROM chapter_recovery"))
            db.checkDatabase(Database.Schema.version)
        }
    }

    @Test
    fun bothClaimsSurviveRestartAndUndoKeepsThePreviousPaths() = runBlocking {
        upgrade()
        val forward = "INSERT INTO chapter_transfer VALUES (7, 1, 'forward', 'queued', 'disk', 'a', 'b')"
        file.connection().use { db ->
            db.trackRelease()
            db.reject(
                "INSERT INTO chapter_relink VALUES " +
                    "(7, 1, 'batch', 2, '/same', '/moved', 1, X'01', X'02', NULL, NULL, NULL, NULL)",
            )
            db.execSQL(
                "INSERT INTO chapter_relink VALUES " +
                    "(7, 1, 'batch', 1, '/same', '/moved', 1, X'01', X'02', 'disk', 'A', 'B', 'file')",
            )
            db.reject(forward)
            db.execSQL("INSERT INTO chapter_file_claim VALUES (7, 'disk', 'a', 'A', 'file', 1)")
            db.reject(forward)
            db.execSQL("INSERT INTO chapter_file_claim VALUES (7, 'disk', 'b', 'B', 'other', 0)")
            db.reject(forward)
            db.execSQL("DELETE FROM chapter_file_claim WHERE path_key = 'b'")
            db.execSQL("INSERT INTO chapter_file_claim VALUES (7, 'disk', 'b', 'B', 'file', 0)")
            db.execSQL("INSERT INTO ${prefix}_release_reference VALUES (20, 'current-key')")
            db.execSQL("INSERT INTO chapter_recovery(id, ${prefix}_key) VALUES (8, 'current-key')")
            db.reject("INSERT INTO chapter_file_claim VALUES (8, 'disk', 'B', 'b', 'other', 1)")
            db.reject("INSERT INTO chapter_file_claim VALUES (8, 'disk', 'a', 'other', 'other', 1)")
            db.reject(forward.replace("'disk'", "'elsewhere'"))
            db.reject(forward.replace("'forward'", "'undo'"))
            val moveAddress = when (type) {
                StoredType.MANGA -> "UPDATE chapter SET remote_url"
                StoredType.NOVELS -> "UPDATE novel_chapters SET url"
            }
            db.execSQL("$moveAddress = '/other' WHERE rowid = 10")
            db.reject(forward)
            db.execSQL("$moveAddress = '/same' WHERE rowid = 10")
            db.execSQL(forward)
            db.reject("DELETE FROM chapter_relink")
            db.reject("DELETE FROM chapter_file_claim")
            db.reject("DELETE FROM ${prefix}_release_reference WHERE chapter_id = 10")
        }
        file.connection().use { db ->
            db.execSQL("PRAGMA foreign_keys = ON")
            assertEquals(1L, db.number("SELECT count(*) FROM chapter_transfer WHERE phase = 'queued'"))
            db.reject("UPDATE chapter_transfer SET direction = 'undo', phase = 'verified'")
            db.execSQL("UPDATE chapter_transfer SET phase = 'verified'")
            db.execSQL("BEGIN IMMEDIATE")
            db.execSQL("DELETE FROM chapter_transfer")
            db.execSQL("DELETE FROM chapter_file_claim")
            db.execSQL("ROLLBACK")
        }
        file.connection().use { db ->
            db.execSQL("PRAGMA foreign_keys = ON")
            assertEquals(1L, db.number("SELECT count(*) FROM chapter_transfer WHERE phase = 'verified'"))
            assertEquals(2L, db.number("SELECT count(*) FROM chapter_file_claim"))
            db.execSQL("BEGIN IMMEDIATE")
            db.execSQL("DELETE FROM chapter_transfer")
            db.execSQL("DELETE FROM chapter_file_claim")
            db.execSQL("INSERT INTO chapter_file_claim VALUES (7, 'disk', 'b', 'B', 'file', 1)")
            db.execSQL("COMMIT")
        }
        file.connection().use { db ->
            db.execSQL("PRAGMA foreign_keys = ON")
            val saved = "SELECT count(*) FROM chapter_relink WHERE old_path = 'A' AND new_path = 'B' " +
                "AND proof = 'file' AND old_state = X'01' AND expected_state = X'02'"
            assertEquals(1L, db.number(saved))
            db.execSQL("INSERT INTO chapter_file_claim VALUES (7, 'disk', 'a', 'A', 'file', 0)")
            db.execSQL("INSERT INTO chapter_transfer VALUES (7, 1, 'undo', 'queued', 'disk', 'b', 'a')")
            db.checkDatabase(Database.Schema.version)
        }
    }

    @Test
    fun aFailedIndexUpgradePreservesReleaseKeysAndDecisionsOnDisk() = runBlocking {
        val previous = object : SqlSchema<QueryResult.AsyncValue<Unit>> by Database.Schema {
            override val version = 94L
        }
        val driver = DatabaseBindings.upgradeDriver(file, previous)
        try {
            driver.executeQuery(null, "SELECT 1", { QueryResult.Value(Unit) }, 0).await()
        } finally {
            driver.close()
        }
        file.connection().use { db ->
            db.checkDatabase(94)
            db.seedDecisions()
            db.execSQL("CREATE INDEX translation_file_address_index ON chapter(remote_name)")
        }
        assertTrue(runCatching { upgradeFrom(94) }.isFailure)
        file.connection().use { db ->
            db.checkDatabase(94)
            assertEquals(0L, db.number("SELECT count(*) FROM sqlite_master WHERE name = 'chapter_active_url_index'"))
            db.assertOriginalReading()
            db.assertDecisions()
            db.execSQL("DROP INDEX translation_file_address_index")
        }
        upgradeFrom(94)
        file.connection().use { it.assertDecisions() }
    }

    private fun SQLiteConnection.assertDecisions() {
        val keys = "SELECT count(*) FROM ${prefix}_release_reference WHERE chapter_id = 10 AND release_key = 'old-key'"
        val decision = "SELECT revision FROM ${prefix}_release_decision WHERE chapter_id = 10 AND field = 'copy'"
        assertEquals(1L, number(keys))
        assertEquals(7L, number(decision))
    }

    @Test
    fun movingAndUndoingAConfirmedRemovalKeepLaterReadingActivity() = transferTrial { files, binding ->
        val id = withLedger { ledger ->
            val id = ledger.queueMove(binding)
            ledger.finishMove(id, files, binding, fresh = true)
            assertEquals(setOf("/plain"), ledger.aliases(type, 1)[30L])
            assertTrue(ReleaseTransfers(ledger).claims(id).isEmpty())
            assertFalse(files.present(binding.from))
            assertEquals(binding.proof, files.proof(binding.to))
            id
        }
        file.connection().use { db ->
            when (type) {
                StoredType.MANGA -> {
                    db.execSQL("UPDATE chapter SET user_bookmark = 1, user_last_page_read = 7 WHERE id = 30")
                    db.execSQL("UPDATE history SET read_at = 2400, read_duration = 55 WHERE chapter_id = 30")
                }
                StoredType.NOVELS -> {
                    db.execSQL("UPDATE novel_chapters SET bookmark = 1, last_text_progress = 7 WHERE _id = 30")
                    db.execSQL("UPDATE novel_history SET last_read = 2400, time_read = 55 WHERE chapter_id = 30")
                }
            }
        }
        withLedger { ledger ->
            val transfers = ReleaseTransfers(ledger)
            val beforeUndo = ledger.plain()
            assertEquals("/moved", beforeUndo.url)
            assertNull(beforeUndo.confirmed)
            assertNull(beforeUndo.since)
            val back = binding.copy(from = binding.to, to = binding.from)
            ledger.atomic {
                val record = checkNotNull(ledger.record(id))
                ledger.undo(type, beforeUndo, record, shadow = null)
                transfers.queue(id, record.sequence, back, undo = true)
            }
            ledger.finishMove(id, files, back, fresh = true)
            val restored = ledger.plain()
            assertEquals("/plain", restored.url)
            assertEquals(1500L, restored.since)
            assertEquals(1500L, restored.since)
            assertNull(restored.confirmed)
            assertEquals(beforeUndo.key, restored.key)
            assertTrue(restored.bookmark)
            assertEquals(7L, restored.progress)
            assertEquals(1L, restored.visits)
            assertEquals(0L, restored.pending)
            assertNull(ledger.record(id))
            assertNull(ledger.aliases(type, 1)[30L])
            val claim = transfers.claims(id).single()
            assertEquals(1L, claim.verified)
            assertEquals(binding.from, claim.relative_path)
            assertEquals(binding.proof, files.proof(binding.from))
            assertFalse(files.present(binding.to))
        }
        file.connection().use { db ->
            val history = when (type) {
                StoredType.MANGA -> "history WHERE read_at = 2400 AND read_duration = 55"
                StoredType.NOVELS -> "novel_history WHERE last_read = 2400 AND time_read = 55"
            }
            assertEquals(1L, db.number("SELECT count(*) FROM $history AND chapter_id = 30"))
        }
    }

    @Test
    fun restartAfterCopyReusesOnlyTheVerifiedBytes() = interruptedTransfer(afterDelete = false)

    @Test
    fun restartAfterDeleteFinishesFromTheVerifiedDestination() = interruptedTransfer(afterDelete = true)

    private fun interruptedTransfer(afterDelete: Boolean) = transferTrial { files, binding ->
        val id = withLedger { ledger ->
            val id = ledger.queueMove(binding)
            val interrupted = IllegalStateException("Interrupted transfer")
            val failure = runCatching {
                ledger.finishMove(id, files, binding, fresh = true) {
                    if (files.present(binding.to) && files.present(binding.from) == !afterDelete) throw interrupted
                }
            }
            assertEquals(interrupted, failure.exceptionOrNull())
            assertEquals(!afterDelete, files.present(binding.from))
            assertEquals(binding.proof, files.proof(binding.to))
            assertEquals(2, ReleaseTransfers(ledger).claims(id).size)
            id
        }
        withLedger { ledger ->
            val reopened = storage()
            assertEquals(1L, ledger.plain().pending)
            ledger.finishMove(id, reopened, binding, fresh = false)
            ledger.finishMove(id, reopened, binding, fresh = false) { error("Already completed") }
            assertEquals(0L, ledger.plain().pending)
            assertEquals(1L, ledger.plain().visits)
            assertTrue(ReleaseTransfers(ledger).claims(id).isEmpty())
            assertFalse(reopened.present(binding.from))
            assertEquals(binding.proof, reopened.proof(binding.to))
        }
    }

    @Test
    fun aChangedSourceKeepsBothClaimsUntilTheOriginalIsRestored() = transferTrial { files, binding ->
        val source = sandbox.root.resolve(binding.from)
        val bytes = source.readBytes()
        val id = withLedger { ledger ->
            val id = ledger.queueMove(binding)
            source.writeBytes(bytes.reversedArray())
            assertTrue(runCatching { ledger.finishMove(id, files, binding, fresh = true) }.isFailure)
            assertNotEquals(binding.proof, files.proof(binding.from))
            assertFalse(files.present(binding.to))
            id
        }
        withLedger { ledger ->
            assertEquals(2, ReleaseTransfers(ledger).claims(id).size)
            assertEquals(1L, ledger.plain().pending)
            source.writeBytes(bytes)
            ledger.finishMove(id, files, binding, fresh = false)
            assertEquals(binding.proof, files.proof(binding.to))
            assertFalse(files.present(binding.from))
        }
    }

    @Test
    fun aClaimedDestinationRollsBackTheAddressAndBothClaims() = transferTrial { files, binding ->
        withLedger { ledger ->
            val other = ledger.bind(type, ledger.rows(type, 1).single { it.id == 20L })
            val transfers = ReleaseTransfers(ledger)
            transfers.protect(other, binding.root, binding.to, binding.proof)
            val original = ledger.plain()
            assertTrue(runCatching { ledger.queueMove(binding) }.isFailure)
            assertEquals(original, ledger.plain())
            assertEquals(binding.to, transfers.claims(other).single().relative_path)
            assertNull(ledger.aliases(type, 1)[30L])
            assertEquals(binding.proof, files.proof(binding.from))
            assertFalse(files.present(binding.to))
        }
        file.connection().use { db ->
            assertEquals(1L, db.number("SELECT count(*) FROM chapter_file_claim"))
            assertEquals(0L, db.number("SELECT count(*) FROM chapter_transfer"))
            assertEquals(0L, db.number("SELECT count(*) FROM chapter_relink"))
        }
    }

    private fun storage() = ChapterFiles(instrumentation.targetContext, checkNotNull(UniFile.fromFile(sandbox.root)))

    private fun transferTrial(block: suspend (ChapterFiles, FileBinding) -> Unit) = runBlocking {
        withTimeout(60_000) {
            upgrade()
            val files = storage()
            val suffix = if (type == StoredType.MANGA) "cbz" else "html"
            val original = sandbox.newFile("old.$suffix")
            when (type) {
                StoredType.MANGA -> ZipOutputStream(original.outputStream()).use {
                    it.putNextEntry(ZipEntry("001.jpg"))
                    it.write(ByteArray(131_073) { index -> index.toByte() })
                    it.closeEntry()
                }
                StoredType.NOVELS -> original.writeText("<p>Chapter content</p>")
            }
            val root = sandbox.root.toURI().toString()
            block(files, FileBinding(root, original.name, "new.$suffix", files.proof(original.name)))
            file.connection().use { it.checkDatabase(Database.Schema.version) }
        }
    }

    private suspend fun <T> withLedger(block: suspend (ReleaseLedger) -> T): T =
        withDatabase { block(ReleaseLedger(it)) }

    private suspend fun ReleaseLedger.plain() = rows(type, 1).single { it.id == 30L }

    private suspend fun ReleaseLedger.queueMove(binding: FileBinding): Long = atomic {
        val id = retain(type, plain(), 1500, confirm = true)
        val transfers = ReleaseTransfers(this)
        transfers.protect(id, binding.root, binding.from, binding.proof)
        val retained = plain()
        assertEquals(1500L, retained.confirmed)
        val linked = link(
            type, retained, "/moved", shadow = null, batch = "test", at = 2000,
            hadAlias = false, hidden = false, file = binding,
        )
        assertEquals(id, linked)
        transfers.queue(id, checkNotNull(record(id)).sequence, binding, undo = false)
        id
    }

    private suspend fun ReleaseLedger.finishMove(
        id: Long,
        files: ChapterFiles,
        binding: FileBinding,
        fresh: Boolean,
        interrupt: suspend () -> Unit = {},
    ) {
        ReleaseTransfers(this).finish(id, binding.root, files, fresh) { record, undo ->
            val current = plain()
            assertEquals(id, current.recovery)
            assertEquals(if (undo) record.old_address else record.new_address, current.url)
            assertEquals(current.id, checkTransfer(type, 1, id, record, undo))
            assertTrue(record.binding(undo).matches(current))
            interrupt()
        }
    }

    private suspend fun upgradeFrom(from: Long) {
        file.connection().use {
            upgradeDatabase(file, it, from, it.number("PRAGMA data_version"))
            it.checkDatabase(Database.Schema.version)
            it.assertOriginalReading()
        }
    }

    // A published library cannot yet have two releases at one address. Let the source reuse
    // the link only after upgrading, so the test also exercises the new active-only index.
    private suspend fun upgrade() {
        upgradeFrom(BASELINE)
        file.connection().use {
            val table = if (type == StoredType.MANGA) "chapter" else "novel_chapters"
            val address = if (type == StoredType.MANGA) "remote_url" else "url"
            it.execSQL("UPDATE $table SET unavailable_at = 900 WHERE rowid = 10")
            it.execSQL("UPDATE $table SET $address = '/same' WHERE rowid = 20")
            it.seedDecisions()
            it.checkDatabase(Database.Schema.version)
        }
    }

    private fun SQLiteConnection.seedDecisions() {
        execSQL("INSERT INTO ${prefix}_release_reference(chapter_id, release_key) VALUES (10, 'old-key')")
        execSQL(
            "INSERT INTO ${prefix}_release_decision(chapter_id, field, cleared, value, origin, revision) " +
                "VALUES (10, 'copy', 1, NULL, 'other', 7)",
        )
    }

    private fun withStore(block: suspend (ReleaseBackupStore, Database) -> Unit) = runBlocking {
        withTimeout(60_000) {
            upgrade()
            withDatabase { db -> block(ReleaseBackupStore(db), db) }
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

    private fun SQLiteConnection.seedManga() {
        execSQL(
            "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, remote_update_strategy, " +
                "remote_memo, user_notes, user_reader_flags, user_chapter_flags, state_chapter_fetch_interval, " +
                "state_initialized) VALUES (1, 1, '/m', 'Book', 0, 0, X'7B7D', '', 0, 0, 1, 1)",
        )
        execSQL(
            "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_chapter_number, remote_order, " +
                "remote_memo, user_read, user_bookmark, user_last_page_read, state_date_fetch) " +
                "VALUES (10, 1, '/same', 'Old', 1.5, 0, X'7B7D', 1, 0, 0, 0), " +
                "(20, 1, '/next', 'New', 2, 1, X'7B7D', 0, 0, 0, 0), " +
                "(30, 1, '/plain', 'Plain', 3, 2, X'7B7D', 0, 0, 0, 0)",
        )
        execSQL(
            "INSERT INTO history(manga_id, chapter_id, read_at, read_duration) VALUES " +
                "(1, 10, 500, 60), (1, 20, 1200, 90), (1, 30, 1300, 20)",
        )
        execSQL("INSERT INTO reading_session(chapter_id, ended_at, duration) VALUES (10, 500, 60)")
    }

    private fun SQLiteConnection.seedNovel() {
        execSQL(
            "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags) " +
                "VALUES (1, 'local', '/n', 'Book', 0, 1, 0)",
        )
        execSQL(
            "INSERT INTO novel_chapters(_id, novel_id, url, name, chapter_number, source_order, read, bookmark, " +
                "date_fetch) VALUES (10, 1, '/same', 'Old', 1.5, 0, 1, 0, 0), " +
                "(20, 1, '/next', 'New', 2, 1, 0, 0, 0), (30, 1, '/plain', 'Plain', 3, 2, 0, 0, 0)",
        )
        execSQL(
            "INSERT INTO novel_history(chapter_id, last_read, time_read) VALUES " +
                "(10, 500, 60), (20, 1200, 90), (30, 1300, 20)",
        )
        execSQL("INSERT INTO novel_reading_session(chapter_id, ended_at, duration) VALUES (10, 500, 60)")
        execSQL("INSERT INTO novel_chapter_words(chapter_id, words, listened_ms) VALUES (10, 50, 17)")
    }

    companion object {
        private const val BASELINE = 90L
        private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
        private val cache get() = instrumentation.targetContext.cacheDir

        @ClassRule
        @JvmField
        val fixtures = TemporaryFolder(cache)

        private val seed get() = fixtures.root.resolve("seed.db")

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
                seed.connection().use { it.checkDatabase(BASELINE) }
            }
        }
    }
}
