package reikai.data.chapter

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.chapter.ChapterSyncConformanceTest.Type
import reikai.domain.library.StoredType
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings

class DownloadReleasesTest {
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `only an explicitly displaced empty chapter releases its name`(type: Type) = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            Database.Schema.create(driver).await()
            val database = DatabaseBindings.providesDatabase(driver)
            val store = DownloadReleases(database)
            val ledger = ReleaseLedger(database)
            val format = if (type == Type.MANGA) StoredType.MANGA else StoredType.NOVELS
            val owners = listOf(1L)
            type.seed(database, "old")
            val original = ledger.rows(format, 1).single()
            val _ = ledger.retain(format, original, at = 500, confirm = false)
            type.sync(database, listOf("new"))
            val before = ledger.rows(format, 1)
            val retained = before.single { it.since != null }
            val target = before.single { it.since == null }
            store.reserved(format, owners).single().id shouldBe original.id
            val _ = ledger.link(format, retained, target.url, target, "manual", 600, false, false, null)

            val rows = store.all(format, owners).associateBy { it.id }
            rows.getValue(original.id).displaced shouldBe false
            rows.getValue(target.id).displaced shouldBe true
            store.reserved(format, owners) shouldBe emptyList()
            store.targets(format, 1, listOf(original.id)).single().scanlator shouldBe null

            val shadow = ledger.rows(format, 1).single { it.id == target.id }
            val transfers = ReleaseTransfers(ledger)
            transfers.protect(checkNotNull(shadow.recovery), "disk", "source/title/file", "proof")
            store.reserved(format, owners).single().id shouldBe target.id
            store.all(format, owners).single { it.id == target.id }.displaced shouldBe false

            transfers.release(transfers.claims(checkNotNull(shadow.recovery)).single())
            val bookmark = if (type == Type.MANGA) "user_bookmark" else "bookmark"
            driver.execute(null, "UPDATE ${type.table} SET $bookmark = 1 WHERE unavailable_at IS NOT NULL", 0).await()
            store.reserved(format, owners).single().id shouldBe target.id
            store.all(format, owners).single { it.id == target.id }.displaced shouldBe false
        } finally {
            driver.close()
        }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `forgetting a link and adding an alias refresh reserved names without chapter edits`(type: Type) = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            Database.Schema.create(driver).await()
            val database = DatabaseBindings.providesDatabase(driver)
            val store = DownloadReleases(database)
            val ledger = ReleaseLedger(database)
            val format = if (type == Type.MANGA) StoredType.MANGA else StoredType.NOVELS
            type.seed(database, "old")
            val _ = ledger.retain(format, ledger.rows(format, 1).single(), 500, confirm = false)
            type.sync(database, listOf("new"))
            val before = ledger.rows(format, 1)
            val retained = before.single { it.since != null }
            val target = before.single { it.since == null }
            val id = ledger.link(format, retained, target.url, target, "manual", 600, false, false, null)
            var reserved: List<DownloadRelease>? = null
            val watch = store.watchOwners(format).onEach {
                reserved = store.reserved(format, listOf(1L))
            }.launchIn(backgroundScope)
            runCurrent()
            reserved shouldBe emptyList<DownloadRelease>()

            ledger.forget(id, 1)
            runCurrent()
            reserved?.single()?.id shouldBe target.id
            when (format) {
                StoredType.MANGA -> database.release_referenceQueries.putMangaAlias(target.id, "former")
                StoredType.NOVELS -> database.release_referenceQueries.putNovelAlias(target.id, "former")
            }
            runCurrent()
            reserved?.single()?.aliases shouldBe listOf("former")
            watch.cancelAndJoin()
        } finally {
            driver.close()
        }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `retained and claimed rows reserve their own paths after an address is reused`(type: Type) = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            Database.Schema.create(driver).await()
            val database = DatabaseBindings.providesDatabase(driver)
            val store = DownloadReleases(database)
            val format = if (type == Type.MANGA) StoredType.MANGA else StoredType.NOVELS
            val prefix = type.name.lowercase()
            suspend fun exec(sql: String) {
                driver.execute(null, sql, 0).await()
            }
            type.seed(database, "c")
            val owner = requireNotNull(store.owner(format, 1))
            store.owners(format, true) shouldBe emptyList()
            exec("UPDATE ${type.table} SET unavailable_at = 500")
            exec("INSERT INTO ${prefix}_release_alias VALUES (1, 'former')")
            type.sync(database, listOf("c", "other"))
            val live = requireNotNull(store.targets(format, 1, listOf(2L, 3L)).singleOrNull { it.url == "c" })
            exec("INSERT OR IGNORE INTO ${prefix}_release_reference VALUES (${live.id}, 'live')")
            exec(
                "INSERT INTO chapter_recovery(id, ${prefix}_key) SELECT 7, release_key " +
                    "FROM ${prefix}_release_reference WHERE chapter_id = ${live.id}",
            )
            exec("INSERT INTO chapter_file_claim VALUES (7, 'disk', 'new', 'src/T/New', 'proof', 0)")
            val owners = listOf(owner.id)
            store.owners(format, true) shouldBe listOf(owner)
            store.claimPaths(format) shouldBe listOf(1L to "src/T/New")
            val all = store.all(format, owners).associateBy { it.id }
            all.size shouldBe 3
            all.getValue(1).unavailableAt shouldBe 500L
            all.getValue(1).aliases shouldBe listOf("former")
            all.getValue(live.id).claims shouldBe listOf(DownloadClaim(live.id, "disk", "src/T/New", false))
            store.reserved(format, owners).associateBy { it.id } shouldBe all.filterKeys { it == 1L || it == live.id }
            store.targets(format, 1, (1L..550L).toList()).map { it.id }.toSet() shouldBe all.keys
            store.targets(format, 2, listOf(1L, live.id)) shouldBe emptyList()
        } finally {
            driver.close()
        }
    }
}
