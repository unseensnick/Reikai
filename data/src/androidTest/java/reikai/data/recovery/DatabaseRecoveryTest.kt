package reikai.data.recovery

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.days

/** A fresh database per case. Each new coordinator stands for a separate process start. */
@RunWith(AndroidJUnit4::class)
class DatabaseRecoveryTest {

    @get:Rule
    val sandbox = TemporaryFolder(cache)

    private lateinit var original: File
    private lateinit var files: RecoveryFiles
    private var time = 1_000_000L
    private var free = Long.MAX_VALUE
    private var build = 8L

    @Before
    fun setUp() {
        original = seed.copyTo(sandbox.root.resolve("reader.db"))
        files = RecoveryFiles(original, sandbox.newFolder("recovery"))
    }

    private fun start() = DatabaseRecovery(files, build = { build }, now = { time }, free = { free })

    private suspend fun upgraded() = start().also {
        assertTrue(it.needsCheck())
        assertNull(it.prepare(OLD_APP))
    }

    @Test
    fun aLegacyDuplicateIsRepairedBeforeTheRecoveryCopyIsVerified() = runBlocking {
        instrumentation.context.assets.open("43.db").use { source ->
            original.outputStream().use { source.copyTo(it) }
        }
        verifyLegacyRepair(43)
    }

    @Test
    fun legacyOrphanAndDamagedIndexBeforeSchema43AreRepairedOnThePrivateCopy() = runBlocking {
        original = sandbox.root.resolve("legacy.db")
        files = RecoveryFiles(original, files.root)
        BundledSQLiteDriver().open(original.absolutePath).use { db ->
            instrumentation.context.assets.open("30.sql").bufferedReader().useLines { statements ->
                statements.filterNot { it.startsWith("--") }.forEach { db.execSQL(it) }
            }
            db.execSQL("PRAGMA foreign_keys = OFF")
            db.execSQL("INSERT INTO novel_history(_id, chapter_id, last_read, time_read) VALUES (1, 999, 500, 60)")
        }
        verifyLegacyRepair(30)
    }

    private suspend fun verifyLegacyRepair(schema: Long) {
        original.connection().use {
            it.execSQL("PRAGMA user_version = $schema")
            it.execSQL(
                "INSERT INTO mangas(_id, source, url, title, status, favorite, initialized, viewer, chapter_flags, " +
                    "cover_last_modified, date_added) VALUES (1, 1, '/m', 'A', 0, 1, 0, 0, 0, 0, 1000)",
            )
            it.execSQL(
                "INSERT INTO chapters(_id, manga_id, url, name, read, bookmark, last_page_read, chapter_number, " +
                    "source_order, date_fetch, date_upload) VALUES (10, 1, '/c', 'One', 1, 1, 5, 1, 0, 0, 0)",
            )
            it.execSQL("INSERT INTO history(_id, chapter_id, last_read, time_read) VALUES (1, 10, 500, 60)")
            // As in SchemaChainMigrationTest.damageUniqueIndex, a damaged index no longer sees the first row.
            it.execSQL("CREATE UNIQUE INDEX damaged ON history(chapter_id) WHERE 0")
            it.execSQL("PRAGMA writable_schema = ON")
            // Reuse the old index pages so the fixture models one broken index, not an orphaned b-tree.
            it.execSQL(
                "UPDATE sqlite_master SET name = 'spare', sql = 'CREATE INDEX spare ON history(chapter_id)' " +
                    "WHERE name = 'sqlite_autoindex_history_1'",
            )
            it.execSQL(
                "UPDATE sqlite_master SET name = 'sqlite_autoindex_history_1', sql = NULL WHERE name = 'damaged'",
            )
        }
        original.connection().use {
            it.execSQL("INSERT INTO history(_id, chapter_id, last_read, time_read) VALUES (2, 10, 700, 40)")
            assertFalse(it.isValid(schema))
        }
        val recovery = upgraded()
        val saved = checkNotNull(recovery.point)
        assertEquals(52L, saved.schema)
        for (file in listOf(files.snapshot(saved), original)) {
            file.connection().use {
                it.checkDatabase(if (file == original) Database.Schema.version else saved.schema)
                assertEquals(100L, it.number("SELECT read_duration FROM history WHERE chapter_id = 10"))
                assertEquals(700L, it.number("SELECT read_at FROM history WHERE chapter_id = 10"))
            }
        }
    }

    private suspend fun upgradeTo(versionToOpen: Long) {
        val schema = object : SqlSchema<QueryResult.AsyncValue<Unit>> by Database.Schema {
            override val version = versionToOpen
        }
        val driver = DatabaseBindings.upgradeDriver(original, schema)
        try {
            driver.executeQuery(null, "SELECT 1", { QueryResult.Value(Unit) }, 0).await()
        } finally {
            driver.close()
        }
    }

    private suspend fun prepareCreditedChapters() {
        upgradeTo(93L)
        original.connection().use {
            it.checkDatabase(93)
            it.execSQL("UPDATE chapter SET remote_scanlators = json_array('A, Inc.', 'B')")
            it.execSQL("INSERT INTO history(id, manga_id, chapter_id, read_at, read_duration) VALUES (9, 1, 1, 4, 50)")
            it.execSQL("INSERT INTO reading_session(_id, chapter_id, ended_at, duration) VALUES (8, 1, 4, 50)")
        }
    }

    @Test
    fun tableRebuildRequiresRecoveryButIndexChangesAloneDoNot() = runBlocking {
        assertFalse(needsSnapshot(94, 95))
        assertTrue(needsSnapshot(92, 93))
        assertTrue(needsSnapshot(93, 95))
        prepareCreditedChapters()
        val coordinator = upgraded()
        val point = checkNotNull(coordinator.point)
        assertEquals(93L, point.schema)
        files.snapshot(point).connection().use { it.checkDatabase(93) }
        original.connection().use {
            it.checkDatabase(Database.Schema.version)
            assertEquals(9L, it.number("SELECT id FROM history WHERE chapter_id = 1"))
            assertEquals(8L, it.number("SELECT _id FROM reading_session WHERE chapter_id = 1"))
            assertEquals(2L, it.number("SELECT json_array_length(remote_scanlators) FROM chapter"))
            assertEquals(1L, it.number("SELECT count(*) FROM chapter WHERE unavailable_at IS NULL"))
        }
    }

    @Test
    fun lostCreditsDuringRebuildRollBackTheEntireTransaction() = runBlocking {
        prepareCreditedChapters()
        original.connection().use {
            it.execSQL(
                "CREATE TRIGGER damage AFTER INSERT ON history " +
                    "BEGIN UPDATE chapter SET remote_scanlators = '[]' WHERE id = new.chapter_id; END",
            )
        }
        assertEquals(RecoveryIssue.UpgradeFailed, start().prepare(OLD_APP))
        original.connection().use {
            it.checkDatabase(93)
            assertEquals(2L, it.number("SELECT json_array_length(remote_scanlators) FROM chapter"))
            assertEquals(9L, it.number("SELECT id FROM history WHERE chapter_id = 1"))
            assertEquals(8L, it.number("SELECT _id FROM reading_session WHERE chapter_id = 1"))
            val query = "SELECT count(*) FROM pragma_table_info('chapter') WHERE name = 'unavailable_at'"
            assertEquals(0L, it.number(query))
        }
    }

    @Test
    fun aNewerDatabaseBlocksRestoreAndTellsTheReaderToUpdate() = runBlocking {
        val originalWorker = upgraded()
        val saved = originalWorker.point
        val newer = Database.Schema.version + 1
        original.connection().use { it.execSQL("PRAGMA user_version = $newer") }
        val worker = start()

        assertEquals(RecoveryIssue.NewerDatabase, worker.prepare(NEW_APP))
        originalWorker.reviewOnRestart()
        assertEquals(RecoveryIssue.NewerDatabase, worker.prepare(NEW_APP))
        worker.choose(RecoveryChoice.RESTORE)
        assertEquals(RecoveryIssue.NewerDatabase, worker.prepare(NEW_APP))
        assertEquals(saved, worker.point)
        assertTrue(runCatching { worker.databaseFile() }.isFailure)
        original.connection().use { assertEquals(newer, it.version) }
    }

    @Test
    fun workerFirstUpgradeIncludesCommittedWalAndKeepsPositions() = runBlocking {
        val worker = start()
        original.connection().use { writer ->
            writer.execSQL("PRAGMA journal_mode=WAL")
            writer.execSQL("PRAGMA wal_autocheckpoint=0")
            writer.execSQL("UPDATE chapter SET user_last_page_read = 11 WHERE id = 1")
            assertTrue(File(original.path + "-wal").length() > 0)

            assertTrue(worker.needsCheck())
            assertNull(worker.prepare(OLD_APP))
        }

        val point = checkNotNull(worker.point)
        assertEquals(OLD_SCHEMA, point.schema)
        assertEquals(OLD_APP, point.appVersion)
        val copy = files.snapshot(point)
        assertEquals(copy.length(), point.bytes)
        copy.connection().use {
            it.checkDatabase(OLD_SCHEMA)
            assertEquals(11L, it.number("SELECT user_last_page_read FROM chapter WHERE id = 1"))
        }
        worker.databaseFile().connection().use {
            it.checkDatabase(Database.Schema.version)
            assertEquals(11L, it.number("SELECT user_last_page_read FROM chapter WHERE id = 1 AND user_bookmark = 1"))
            assertEquals(875L, it.number("SELECT last_text_progress FROM novel_chapters WHERE _id = 1"))
            assertEquals(500L, it.number("SELECT listened_ms FROM novel_chapter_words WHERE chapter_id = 1"))
            assertEquals(1L, it.number("SELECT json_array_length(remote_scanlators) FROM chapter WHERE id = 1"))
            assertEquals(0L, it.number("SELECT json_array_length(scanlators) FROM novel_chapters WHERE _id = 1"))
        }
        val foreground = start()
        assertFalse(foreground.admitOriginal())
        assertFalse(foreground.needsCheck())
        assertEquals(original, foreground.databaseFile())
        assertEquals(point, foreground.point)
    }

    @Test
    fun restoreAfterOriginalIsGoneRebindsQueuesAndAppliesMarkerOnce() = runBlocking {
        val initial = upgraded()
        val queues = listOf(
            "active_downloads",
            "active_novel_downloads",
            "chapters_to_delete",
            "novel_chapters_to_delete",
            "epub-export",
            "pages-export",
            "translation_queue.json",
            "translation_queue.unreadable.json",
        )
        assertEquals(queues, queues.map(initial::queueName))
        assertTrue(original.delete())

        val worker = start()
        assertTrue(worker.needsCheck())
        assertEquals(RecoveryIssue.Review, worker.prepare(NEW_APP))
        assertTrue(runCatching { worker.databaseFile() }.isFailure)
        assertTrue(runCatching { worker.queueName(queues.first()) }.isFailure)
        worker.choose(RecoveryChoice.RESTORE)
        assertNull(worker.prepare(NEW_APP))

        val selected = worker.databaseFile()
        assertNotEquals(original, selected)
        selected.connection().use {
            it.checkDatabase(Database.Schema.version)
            assertEquals(6L, it.number("SELECT user_last_page_read FROM chapter WHERE id = 1"))
        }
        val restored = queues.map(worker::queueName)
        assertTrue(queues.intersect(restored.toSet()).isEmpty())
        assertEquals(queues.size, restored.distinct().size)
        val next = start()
        assertNull(next.prepare(NEW_APP))
        assertEquals(selected, next.databaseFile())
        assertEquals(restored, queues.map(next::queueName))
        assertEquals(OLD_APP, next.migrationFromVersion(NEW_APP))
        next.markerApplied()
        val afterMarker = start()
        assertFalse(afterMarker.admitOriginal())
        assertFalse(afterMarker.needsCheck())
        assertEquals(selected, afterMarker.databaseFile())
        assertEquals(restored, queues.map(afterMarker::queueName))
        assertEquals(NEW_APP, afterMarker.migrationFromVersion(NEW_APP))
    }

    @Test
    fun crashProcessCanOnlyAskTheNextLaunchToReviewTheSameCopy() = runBlocking {
        assertNull(start().crashReviewId())
        val first = upgraded()
        val crash = start()
        original.writeText("unreadable")
        val id = checkNotNull(crash.crashReviewId())
        assertEquals(first.point?.id, id)
        assertFalse(files.read().review)
        assertTrue(runCatching { crash.reviewOnRestart("another-copy") }.isFailure)
        assertFalse(files.read().review)

        crash.reviewOnRestart(id)
        val restart = start()
        assertTrue(restart.needsCheck())
        assertEquals(RecoveryIssue.Review, restart.prepare(NEW_APP))
        assertEquals("unreadable", original.readText())
        assertTrue(runCatching { crash.databaseFile() }.isFailure)
    }

    @Test
    fun aStaleCrashScreenCannotReviveAPurgedOrMissingCopy() = runBlocking {
        val first = upgraded()
        val crash = start()
        val id = checkNotNull(crash.crashReviewId())
        assertTrue(files.snapshot(checkNotNull(first.point)).delete())
        assertNull(start().crashReviewId())
        assertTrue(runCatching { crash.reviewOnRestart(id) }.isFailure)
        assertTrue(first.purge())
        assertNull(start().crashReviewId())
        assertTrue(runCatching { crash.reviewOnRestart(id) }.isFailure)
        assertFalse(files.read().review)
    }

    @Test
    fun unresolvedReviewProtectsExpiredCopyUntilCancelled() = runBlocking {
        val first = upgraded()
        val copy = files.snapshot(checkNotNull(first.point))
        assertEquals(7, first.days)
        first.retain(1)
        first.reviewOnRestart()
        time += 2.days.inWholeMilliseconds

        val worker = start()
        assertEquals(RecoveryIssue.Review, worker.prepare(NEW_APP))
        assertEquals(1, worker.days)
        assertTrue(copy.isFile)
        worker.choose(RecoveryChoice.CANCEL)
        assertNull(worker.prepare(NEW_APP))
        assertFalse(copy.exists())
        assertFalse(worker.hasCopy())
        assertTrue(original.isFile)
    }

    @Test
    fun purgeWaitsForACopyInProgressAndRemovesThePublishedPoint() = runBlocking(Dispatchers.IO) {
        val allocating = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        val coordinator = DatabaseRecovery(files, build = { build }, free = {
            val _ = allocating.complete(Unit)
            check(resume.await(15, TimeUnit.SECONDS))
            free
        })
        val opening = async { coordinator.prepare(OLD_APP) }
        withTimeout(15_000) { allocating.await() }
        // Enter on the same dispatcher so the purge reaches the coordinator lock before the copy resumes.
        val purging = async(start = CoroutineStart.UNDISPATCHED) { coordinator.purge() }
        try {
            assertFalse(purging.isCompleted)
        } finally {
            resume.countDown()
        }

        assertNull(opening.await())
        assertTrue(purging.await())
        assertNull(files.read().point)
        assertFalse(checkNotNull(files.root.list()).any { it.startsWith("copy-") })
        original.connection().use { it.checkDatabase(Database.Schema.version) }
    }

    @Test
    fun interruptedPurgeCannotReselectPrivateCopiesAndSparesUserBackup() = runBlocking {
        val first = upgraded()
        val copy = files.snapshot(checkNotNull(first.point))
        val personal = copy.copyTo(sandbox.root.resolve("manual.tachibk"))
        val stale = files.root.resolve("live-00000000-0000-0000-0000-000000000001.db-wal")
        // A nonempty directory at an owned path refuses deletion even on a writable test filesystem.
        assertTrue(stale.mkdir())
        val blocker = stale.resolve("busy")
        assertTrue(blocker.createNewFile())

        assertFalse(first.purge())
        assertTrue(files.read().purging)
        assertNull(files.read().point)
        assertEquals(RecoveryIssue.Failure, start().prepare(NEW_APP))
        assertTrue(blocker.delete())

        val worker = start()
        assertNull(worker.prepare(NEW_APP))
        assertFalse(worker.hasCopy())
        assertFalse(stale.exists())
        assertFalse(copy.exists())
        personal.connection().use { it.checkDatabase(OLD_SCHEMA) }
        original.connection().use { it.checkDatabase(Database.Schema.version) }
    }

    @Test
    fun lowSpaceOnlyPermitsSkippingTheCopyWhenTheUpgradeFits() = runBlocking {
        val worker = start()
        free = 0L
        val required = worker.prepare(OLD_APP) as RecoveryIssue.Storage
        assertFalse(required.canSkip)
        worker.choose(RecoveryChoice.SKIP)
        assertEquals(required, worker.prepare(OLD_APP))
        original.connection().use { assertEquals(OLD_SCHEMA, it.version) }

        free = required.required
        val withCopy = worker.prepare(OLD_APP) as RecoveryIssue.Storage
        assertTrue(withCopy.canSkip)
        assertTrue(withCopy.required > required.required)
        worker.choose(RecoveryChoice.SKIP)
        assertNull(worker.prepare(OLD_APP))
        assertFalse(worker.hasCopy())
        original.connection().use { it.checkDatabase(Database.Schema.version) }
    }

    @Test
    fun approvedReplacementRestoresItsOwnStateAndRetiresOnlyTheOldGeneration() = runBlocking {
        val first = checkNotNull(upgraded().point)
        val _ = seed.copyTo(original, overwrite = true)
        original.connection().use { it.execSQL("UPDATE chapter SET user_last_page_read = 8 WHERE id = 1") }
        val second = start()
        assertEquals(RecoveryIssue.Replace, second.prepare(NEW_APP))
        assertTrue(files.snapshot(first).isFile)
        second.choose(RecoveryChoice.REPLACE)
        assertNull(second.prepare(NEW_APP))
        val replacement = checkNotNull(second.point)
        assertNotEquals(first.id, replacement.id)
        assertTrue(files.snapshot(replacement).isFile)
        assertFalse(files.snapshot(first).exists())

        original.connection().use { it.execSQL("UPDATE chapter SET user_last_page_read = 15 WHERE id = 1") }
        second.reviewOnRestart()
        val restart = start()
        restart.choose(RecoveryChoice.RESTORE)
        assertNull(restart.prepare(NEW_APP))

        assertFalse(original.exists())
        assertEquals(NEW_APP, restart.migrationFromVersion(OLD_APP))
        restart.databaseFile().connection().use {
            it.checkDatabase(Database.Schema.version)
            assertEquals(8L, it.number("SELECT user_last_page_read FROM chapter WHERE id = 1"))
        }
    }

    @Test
    fun aBadReplacementCannotDisplaceTheExistingRecoveryPoint() = runBlocking {
        val old = checkNotNull(upgraded().point)
        // Simulate another qualifying upgrade with a source that fails the copy's foreign key check.
        val _ = seed.copyTo(original, overwrite = true)
        original.connection().use {
            it.execSQL("PRAGMA foreign_keys=OFF")
            it.execSQL("INSERT INTO novel_history VALUES (9, 500, 300, 100)")
        }
        val second = start()
        assertEquals(RecoveryIssue.Replace, second.prepare(NEW_APP))
        second.choose(RecoveryChoice.REPLACE)
        assertEquals(RecoveryIssue.Failure, second.prepare(NEW_APP))

        assertEquals(old, files.read().point)
        files.snapshot(old).connection().use { it.checkDatabase(OLD_SCHEMA) }
        original.connection().use { assertEquals(OLD_SCHEMA, it.version) }
    }

    @Test
    fun aCommitAfterTheSnapshotStopsTheUpgradeWithoutDiscardingTheWrite() = runBlocking {
        original.connection().use { observer ->
            val revision = observer.number("PRAGMA data_version")
            original.connection().use {
                it.execSQL("UPDATE chapter SET user_last_page_read = 12 WHERE id = 1")
            }
            assertNotEquals(revision, observer.number("PRAGMA data_version"))

            val attempt = runCatching { upgradeDatabase(original, observer, OLD_SCHEMA, revision) }

            assertTrue(attempt.isFailure)
            assertEquals(OLD_SCHEMA, observer.version)
            assertEquals(12L, observer.number("SELECT user_last_page_read FROM chapter WHERE id = 1"))
        }
    }

    @Test
    fun aChangedBookmarkRollsBackConversionAndBlocksAutomaticRetry() = runBlocking {
        original.connection().use {
            it.execSQL(
                "CREATE TRIGGER damage AFTER UPDATE OF scanlator ON novel_chapters " +
                    "BEGIN UPDATE chapter SET user_bookmark = 0 WHERE id = 1; END",
            )
        }
        assertEquals(RecoveryIssue.UpgradeFailed, start().prepare(OLD_APP))
        original.connection().use {
            assertEquals(OLD_SCHEMA, it.version)
            assertEquals(1L, it.number("SELECT user_bookmark FROM chapter WHERE id = 1"))
            it.execSQL("DROP TRIGGER damage")
        }

        assertEquals(RecoveryIssue.UpgradeFailed, start().prepare(OLD_APP))
        build++
        assertNull(start().prepare(OLD_APP))
        original.connection().use { it.checkDatabase(Database.Schema.version) }
    }

    @Test
    fun independentLocalAdditionsAndRemovalsAllowRestore() = runBlocking {
        val first = upgraded()
        original.connection().use {
            it.execSQL("DELETE FROM chapter WHERE id = 1")
            it.execSQL(
                "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, chapter_number, " +
                    "source_order, date_fetch) VALUES (2, 1, '/n/2', 'Two', 0, 0, 2, 2, 0)",
            )
        }
        first.reviewOnRestart()
        val restore = start()
        restore.choose(RecoveryChoice.RESTORE)
        assertNull(restore.prepare(NEW_APP))
        restore.databaseFile().connection().use {
            it.checkDatabase(Database.Schema.version)
            assertEquals(6L, it.number("SELECT user_last_page_read FROM chapter WHERE id = 1"))
            assertEquals(1L, it.number("SELECT count(*) FROM novel_chapters"))
        }
    }

    @Test
    fun aLocalReplacementWithANewIdAndPathStillBlocksRecovery() = runBlocking {
        upgraded()
        original.connection().use {
            it.execSQL("DELETE FROM novel_chapter_words")
            it.execSQL("UPDATE novel_chapters SET _id = 2, url = '/n/moved' WHERE _id = 1")
        }
        assertFileConflict()
    }

    @Test
    fun movedLocalFileBlocksRestoreAndKeepsTheCurrentGeneration() = runBlocking {
        val first = upgraded()
        original.connection().use {
            it.execSQL("UPDATE novel_chapters SET url = '/moved' WHERE _id = 1")
        }
        first.reviewOnRestart()
        val restore = start()
        restore.choose(RecoveryChoice.RESTORE)

        assertEquals(RecoveryIssue.FileConflict, restore.prepare(NEW_APP))

        assertEquals(original, files.selected(files.read().active))
        assertTrue(files.read().review)
        original.connection().use {
            assertEquals(1L, it.number("SELECT count(*) FROM novel_chapters WHERE url = '/moved'"))
        }
    }

    private suspend fun prepareTransfer() {
        upgraded()
        original.connection().use {
            it.execSQL("INSERT INTO manga_release_reference VALUES (1, 'release')")
            it.execSQL("INSERT INTO chapter_recovery(id, manga_key) VALUES (1, 'release')")
            it.execSQL("INSERT INTO chapter_file_claim VALUES (1, 'root', 'a', 'A', 'proof', 1)")
            it.execSQL("INSERT INTO chapter_file_claim VALUES (1, 'root', 'b', 'B', 'proof', 0)")
            it.execSQL(
                "INSERT INTO chapter_relink VALUES (1, 1, 'batch', 1, '/m/1', 'new', 1, X'01', X'02', " +
                    "'root', 'A', 'B', 'proof')",
            )
            it.checkDatabase(Database.Schema.version)
        }
    }

    private fun saveCurrentGeneration() {
        val state = files.read()
        val point = checkNotNull(state.point).copy(id = UUID.randomUUID().toString(), schema = Database.Schema.version)
        val copy = files.snapshot(point)
        original.connection().use { it.snapshot(copy, point.schema) }
        files.publish(state.copy(point = point.copy(bytes = copy.length())))
    }

    private fun queueTransfer() {
        original.connection().use {
            it.execSQL("INSERT INTO chapter_transfer VALUES (1, 1, 'forward', 'queued', 'root', 'a', 'b')")
        }
    }

    private suspend fun assertFileConflict(expected: RecoveryIssue = RecoveryIssue.FileConflict) {
        for (action in listOf(RecoveryChoice.RESTORE, RecoveryChoice.RESTORE_DAMAGED)) {
            val restore = start()
            restore.choose(action)
            assertEquals(expected, restore.prepare(NEW_APP))
            assertEquals(original, files.selected(files.read().active))
        }
    }

    @Test
    fun aClaimCannotFollowAReassignedOnlineRelease() = runBlocking {
        prepareTransfer()
        original.connection().use { it.execSQL("UPDATE manga SET source_id = 9 WHERE id = 1") }
        saveCurrentGeneration()
        original.connection().use { it.execSQL("UPDATE manga SET remote_url = '/different' WHERE id = 1") }
        assertFileConflict()
    }

    @Test
    fun interruptedUpgradeBeforeTheFileJournalCanRecover() = runBlocking { restoreOlderLibrary(75) }

    @Test
    fun interruptedUpgradeBeforeTheMoveQueueCanRecover() = runBlocking { restoreOlderLibrary(91) }

    private suspend fun restoreOlderLibrary(version: Long) {
        createHistoricalDatabase(original, version)
        val saved = upgraded().point
        assertEquals(version, saved?.schema)
        val _ = files.snapshot(checkNotNull(saved)).copyTo(original, overwrite = true)
        val restore = start()
        restore.choose(RecoveryChoice.RESTORE)
        assertNull(restore.prepare(NEW_APP))
        restore.databaseFile().connection().use { it.checkDatabase(Database.Schema.version) }
    }

    @Test
    fun aDatabaseOnlyLinkRepairLeavesTheSnapshotUsable() = runBlocking {
        upgraded()
        original.connection().use {
            it.execSQL("INSERT INTO manga_release_reference VALUES (1, 'release')")
            it.execSQL("INSERT INTO chapter_recovery(id, manga_key) VALUES (1, 'release')")
            it.execSQL(
                "INSERT INTO chapter_relink VALUES (1, 1, 'batch', 1, '/before', '/m/1', 1, X'01', X'02', " +
                    "NULL, NULL, NULL, NULL)",
            )
        }
        val restore = start()
        restore.choose(RecoveryChoice.RESTORE)
        assertNull(restore.prepare(NEW_APP))
        restore.databaseFile().connection().use { assertEquals(0L, it.number("SELECT count(*) FROM chapter_relink")) }
    }

    @Test
    fun newlyDiscoveredLocalSeriesLeaveTheSnapshotUsable() = runBlocking {
        upgraded()
        original.connection().use {
            it.execSQL(
                "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, remote_update_strategy, " +
                    "remote_memo, user_favorite_at, user_notes, user_reader_flags, user_chapter_flags, " +
                    "state_chapter_fetch_interval, state_initialized) " +
                    "VALUES (2, 0, '/new', 'Added', 0, 0, X'7B7D', 1, '', 0, 0, 1, 1)",
            )
            it.execSQL(
                "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                    "VALUES (2, 'local', '/new', 'Added', 0, 1, 0, 1)",
            )
        }
        val restore = start()
        restore.choose(RecoveryChoice.RESTORE)
        assertNull(restore.prepare(NEW_APP))
        restore.databaseFile().connection().use {
            assertEquals(1L, it.number("SELECT count(*) FROM manga"))
            assertEquals(1L, it.number("SELECT count(*) FROM novels"))
        }
    }

    @Test
    fun matchingClaimsAndUndoRecordsAllowRecovery() = runBlocking {
        prepareTransfer()
        saveCurrentGeneration()
        val restore = start()
        restore.choose(RecoveryChoice.RESTORE)
        assertNull(restore.prepare(NEW_APP))
        restore.databaseFile().connection().use {
            assertEquals(2L, it.number("SELECT count(*) FROM chapter_file_claim"))
        }
    }

    @Test
    fun aPendingTransferInTheLiveLibraryBlocksRecovery() = runBlocking {
        prepareTransfer()
        saveCurrentGeneration()
        queueTransfer()
        assertFileConflict(RecoveryIssue.PendingMove)
    }

    @Test
    fun aPendingTransferInTheSnapshotCannotReplay() = runBlocking {
        prepareTransfer()
        queueTransfer()
        saveCurrentGeneration()
        original.connection().use { it.execSQL("DELETE FROM chapter_transfer") }
        assertFileConflict(RecoveryIssue.PendingMove)
    }

    @Test
    fun changedFileOwnershipBlocksRecoveryEvenWithoutPendingWork() = runBlocking {
        prepareTransfer()
        saveCurrentGeneration()
        original.connection().use { it.execSQL("DELETE FROM chapter_file_claim WHERE verified = 0") }
        assertFileConflict()
    }

    @Test
    fun recoveryCannotReinstateAnObsoleteUndoRecord() = runBlocking {
        prepareTransfer()
        saveCurrentGeneration()
        original.connection().use { it.execSQL("DELETE FROM chapter_relink") }
        assertFileConflict()
    }

    @Test
    fun aMissingOriginalCannotReviveFileClaims() = runBlocking {
        prepareTransfer()
        saveCurrentGeneration()
        original.writeBytes(byteArrayOf())
        assertFileConflict()
    }

    @Test
    fun aSnapshotWithoutFileTablesStillRestoresOverAnUnchangedOlderLibrary() = runBlocking {
        upgraded()
        val _ = seed.copyTo(original, overwrite = true)
        val restore = start()
        restore.choose(RecoveryChoice.RESTORE)
        assertNull(restore.prepare(NEW_APP))
        restore.databaseFile().connection().use { it.checkDatabase(Database.Schema.version) }
    }

    @Test
    fun interruptedSkipCannotReplaceTheEarlierCopy() = runBlocking {
        val first = checkNotNull(upgraded().point)
        val _ = seed.copyTo(original, overwrite = true)
        files.publish(files.read().copy(pending = true, skipped = true))
        val next = start()
        assertNull(next.prepare(NEW_APP))
        assertEquals(first, next.point)
        assertTrue(files.snapshot(first).isFile)
    }

    @Test
    fun aCommittedUpgradeFromAnOlderBuildFinishesBeforeRetiringItsSnapshot() = runBlocking {
        val saved = checkNotNull(upgraded().point)
        val _ = seed.copyTo(original, overwrite = true)
        upgradeTo(94L)
        files.publish(files.read().copy(pending = true))
        val next = start()
        assertNull(next.prepare(NEW_APP))
        assertFalse(files.read().pending)
        assertEquals(saved, next.point)
        assertTrue(files.snapshot(saved).isFile)
        original.connection().use { it.checkDatabase(Database.Schema.version) }
    }

    @Test
    fun interruptedUpgradeReusesAVerifiedPointOnlyForTheSameData() = runBlocking {
        val first = checkNotNull(upgraded().point)
        val _ = seed.copyTo(original, overwrite = true)
        files.publish(files.read().copy(pending = true))
        original.connection().use { it.execSQL("UPDATE chapter SET user_last_page_read = 14 WHERE id = 1") }
        val next = start()
        assertEquals(RecoveryIssue.Replace, next.prepare(NEW_APP))
        assertEquals(first, next.point)
    }

    @Test
    fun aDamagedPendingCopyCanBeReplacedFromTheUntouchedOriginal() = runBlocking {
        val first = checkNotNull(upgraded().point)
        val _ = seed.copyTo(original, overwrite = true)
        files.publish(files.read().copy(pending = true))
        val copy = files.snapshot(first)
        RandomAccessFile(copy, "rw").use { it.writeByte(0) }
        assertEquals(first.bytes, copy.length())
        val next = start()
        assertEquals(RecoveryIssue.Replace, next.prepare(OLD_APP))
        assertTrue(copy.exists())
        original.connection().use { it.checkDatabase(OLD_SCHEMA) }
        next.choose(RecoveryChoice.REPLACE)
        assertNull(next.prepare(OLD_APP))
        assertFalse(copy.exists())
        files.snapshot(checkNotNull(next.point)).connection().use { it.checkDatabase(OLD_SCHEMA) }
        original.connection().use { it.checkDatabase(Database.Schema.version) }
    }

    @Test
    fun emptyOriginalMustNotSilentlyStartANewLibrary() = runBlocking {
        val first = upgraded()
        original.writeBytes(byteArrayOf())
        val next = start()
        assertEquals(RecoveryIssue.Review, next.prepare(NEW_APP))
        assertEquals(first.point, next.point)
        next.choose(RecoveryChoice.RESTORE)
        assertNull(next.prepare(NEW_APP))
        next.databaseFile().connection().use { assertEquals(6L, it.number("SELECT user_last_page_read FROM chapter")) }
    }

    @Test
    fun failedRestorationLeavesTheHealthyLibraryAvailable() = runBlocking {
        val first = upgraded()
        files.snapshot(checkNotNull(first.point)).connection().use {
            it.execSQL(
                "CREATE TRIGGER change_mark AFTER UPDATE OF scanlator ON novel_chapters " +
                    "BEGIN UPDATE chapter SET user_bookmark = 0 WHERE id = 1; END",
            )
        }
        val saved = checkNotNull(first.point)
        files.publish(files.read().copy(point = saved.copy(bytes = files.snapshot(saved).length())))
        first.reviewOnRestart()
        val next = start()
        next.choose(RecoveryChoice.RESTORE)
        assertEquals(RecoveryIssue.Failure, next.prepare(NEW_APP))
        assertNull(files.read().failedBuild)
        next.choose(RecoveryChoice.CANCEL)
        assertNull(next.prepare(NEW_APP))
        assertEquals(original, next.databaseFile())
    }

    @Test
    fun unreadableOriginalRemainsUntilTheRecoveryPointIsRemoved() = runBlocking {
        val first = upgraded()
        first.reviewOnRestart()
        original.writeText("unreadable")
        val next = start()
        next.choose(RecoveryChoice.RESTORE)
        assertEquals(RecoveryIssue.Damaged, next.prepare(NEW_APP))
        next.choose(RecoveryChoice.RESTORE_DAMAGED)
        assertNull(next.prepare(NEW_APP))
        assertEquals("unreadable", original.readText())
        next.databaseFile().connection().use { it.checkDatabase(Database.Schema.version) }
        assertTrue(next.purge())
        assertFalse(original.exists())
        assertTrue(next.databaseFile().isFile)
    }

    @Test
    fun missingSelectionCannotDiscardTheOnlyRecoveredDatabase() = runBlocking {
        val first = upgraded()
        first.reviewOnRestart()
        val next = start()
        next.choose(RecoveryChoice.RESTORE)
        assertNull(next.prepare(NEW_APP))
        val selected = next.databaseFile()
        assertTrue(files.root.resolve("selection.json").delete())
        val restart = start()
        assertTrue(restart.needsCheck())
        assertEquals(RecoveryIssue.Failure, restart.prepare(NEW_APP))
        assertTrue(selected.isFile)
        assertFalse(original.exists())
    }

    @Test
    fun postSnapshotMovesNeedVerificationEvenWhenTheOriginalIsGone() = runBlocking {
        val initial = upgraded()
        files.publish(files.read().copy(localChange = true))
        assertTrue(original.delete())
        val next = start()
        next.choose(RecoveryChoice.RESTORE)
        assertEquals(RecoveryIssue.FileConflict, next.prepare(NEW_APP))
        assertEquals(initial.point, next.point)
    }

    @Test
    fun expiryChecksTheCurrentPresetEvenWhenOldWorkWakesUp() = runBlocking {
        val first = upgraded()
        val copy = files.snapshot(checkNotNull(first.point))
        first.retain(30)
        time += 8.days.inWholeMilliseconds
        assertTrue(first.expireIfDue())
        assertTrue(copy.isFile)
        first.retain(7)
        assertFalse(copy.exists())
        assertFalse(first.hasCopy())
        assertTrue(original.isFile)
    }

    companion object {
        private const val OLD_SCHEMA = 90L
        private const val OLD_APP = 206
        private const val NEW_APP = 217
        private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
        private val cache get() = instrumentation.targetContext.cacheDir

        @ClassRule
        @JvmField
        val fixtures = TemporaryFolder(cache)

        private val seed get() = fixtures.root.resolve("seed.db")

        private suspend fun createHistoricalDatabase(file: File, target: Long) {
            instrumentation.context.assets.open("43.db").use { source ->
                file.outputStream().use { output -> source.copyTo(output) }
            }
            file.connection().use { it.execSQL("PRAGMA user_version = 43") }
            val baseline = object : SqlSchema<QueryResult.AsyncValue<Unit>> by Database.Schema {
                override val version = target
            }
            val driver = DatabaseBindings.upgradeDriver(file, baseline)
            try {
                driver.executeQuery(null, "SELECT 1", { QueryResult.Value(Unit) }, 0).await()
            } finally {
                driver.close()
            }
        }

        // Build the last public nightly schema once, using the same migrations and bundled engine as the app.
        @BeforeClass
        @JvmStatic
        fun prepareSeed() = runBlocking {
            createHistoricalDatabase(seed, OLD_SCHEMA)
            seed.connection().use {
                it.execSQL(
                    "INSERT INTO manga(id, source_id, remote_url, remote_title, " +
                        "remote_status, remote_update_strategy, " +
                        "remote_memo, user_favorite_at, user_notes, user_reader_flags, user_chapter_flags, " +
                        "state_chapter_fetch_interval, state_initialized) " +
                        "VALUES (1, 0, '/m', 'Book', 0, 0, X'7B7D', 1, '', 0, 0, 1, 1)",
                )
                it.execSQL(
                    "INSERT INTO chapter(id, manga_id, remote_url, remote_name, " +
                        "remote_scanlator, remote_chapter_number, " +
                        "remote_order, remote_memo, user_read, user_bookmark, user_last_page_read, state_date_fetch) " +
                        "VALUES (1, 1, '/m/1', 'One', 'A, Inc.', 1, 1, X'7B7D', 0, 1, 6, 0)",
                )
                it.execSQL(
                    "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                        "VALUES (1, 'local', '/n', 'Book', 0, 1, 0, 1)",
                )
                it.execSQL(
                    "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, last_text_progress, " +
                        "chapter_number, source_order, date_fetch, scanlator) " +
                        "VALUES (1, 1, '/n/1', 'One', 0, 1, 875, 1, 1, 0, '  ')",
                )
                it.execSQL("INSERT INTO novel_chapter_words(chapter_id, words, listened_ms) VALUES (1, 50, 500)")
                it.checkDatabase(OLD_SCHEMA)
            }
        }
    }
}
