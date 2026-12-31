package reikai.translate

import android.media.MediaScannerConnection
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.hippo.unifile.UniFile
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.chapter.ReleaseLedger
import reikai.data.translate.EntryTranslationSettingsRepositoryImpl
import reikai.data.translate.TranslationCacheRepositoryImpl
import reikai.data.translate.TranslationFileBindings
import reikai.domain.library.StoredType
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.RenewedChapter
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import kotlin.time.Instant

class RemoteTranslationBindingTest {

    @TempDir
    lateinit var root: File

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database
    private val ledger by lazy { ReleaseLedger(database) }

    @BeforeEach
    fun setUp() = runTest {
        stubUniFileStatics()
        mockkStatic(MediaScannerConnection::class)
        every { MediaScannerConnection.scanFile(any(), any(), any(), any()) } just Runs
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
        Database.Schema.create(driver).await()
        database = DatabaseBindings.providesDatabase(driver)
        driver.execute(
            null,
            "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, state_initialized, " +
                "user_reader_flags, user_chapter_flags, user_favorite_at, remote_update_strategy, " +
                "state_chapter_fetch_interval, user_notes, remote_memo) VALUES " +
                "(1, 1, 'u', 'T', 0, 0, 0, 0, 0, 0, 0, '', '{}')",
            0,
        ).await()
        driver.execute(
            null,
            "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                "VALUES (1, '1', 'u', 'T', 0, 0, 0, 0)",
            0,
        ).await()
        Unit
    }

    @AfterEach
    fun tearDown() {
        driver.close()
        unstubUniFileStatics()
        unmockkStatic(MediaScannerConnection::class)
    }

    private fun folder(): TranslationFolder {
        val storage = mockk<StorageManager> {
            every { getTranslationsDirectory() } returns UniFile.fromFile(root)
            every { changes } returns MutableSharedFlow()
        }
        return TranslationFolder(
            mockk(),
            storage,
            TranslationFileBindings(database),
            TranslationLinksDue(EmittingPreferenceStore()),
        )
    }

    private suspend fun insert(type: StoredType, url: String): TranslatedChapter {
        val fetched = Instant.fromEpochMilliseconds(1)
        return when (type) {
            StoredType.MANGA -> {
                val id = database.chapterQueries.insertReturningId(
                    1, url, "One", null, 1.0, null, 1,
                    JsonObject(
                        emptyMap(),
                    ),
                    false, false, 0, fetched, 0, null, emptyList(),
                ).awaitAsOne()
                TranslatedSeries.manga(1, 1, "u").chapter(id, "One", url)
            }
            StoredType.NOVELS -> {
                database.novel_chaptersQueries.insert(
                    1, url, "One", false, false, 0, 1.0, 1, fetched, null, "", null, 1.0, null, emptyList(),
                )
                val id = database.novel_chaptersQueries.selectLastInsertedRowId().awaitAsOne()
                TranslatedSeries.novel(1, "1", "u").chapter(id, "One", url)
            }
        }
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an untranslated release does not inherit renewal receipts at its next address`(type: StoredType) =
        runTest {
            val _ = insert(type, "/old")
            val cache = TranslationCacheRepositoryImpl(database)
            val next = RenewedChapter(type, 1, "/new", "en")
            cache.renew(listOf(next), 5)
            cache.keepRenewed(type, 1, "/new", listOf("old-answer"))
            val before = ledger.rows(type, 1L).single()
            val _ = ledger.atomic { ledger.link(type, before, "/new", null, "refresh", 20, false, false, null) }
            cache.renewedAt(next) shouldBe null
            cache.renewedAmong(next, listOf("old-answer")) shouldBe emptySet()
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `stale renewal and fix rows cannot abort a link or displace paid answers`(type: StoredType) = runTest {
        val old = insert(type, "/old")
        val settings = EntryTranslationSettingsRepositoryImpl(database)
        val cache = TranslationCacheRepositoryImpl(database)
        val next = RenewedChapter(type, 1, "/new", "en")
        for ((url, epoch) in listOf(old.chapterUrl to "first", "/new" to "second")) {
            settings.restore(
                type,
                1,
                EntryTranslationSettings(
                    chapterEpochs = mapOf(url to epoch),
                    chapterFix = mapOf(url to (epoch == "first")),
                ),
            )
            cache.renew(listOf(RenewedChapter(type, 1, url, "en")), if (epoch == "first") 5 else 15)
            cache.keepRenewed(type, 1, url, listOf(epoch))
        }

        val before = ledger.rows(type, 1L).single()
        val _ = ledger.atomic { ledger.link(type, before, "/new", null, "refresh", 20, false, false, null) }
        val own = settings.settingsOf(type, listOf(1L)).getValue(1L)
        own.chapterFix["/new"] shouldBe true
        own.chapterEpochs["/new"] shouldBe "first"
        cache.renewedAt(next) shouldBe 5L
        cache.renewedAmong(next, listOf("first", "second")) shouldBe setOf("first")
        own.chapterEpochs.values.toSet() shouldBe setOf("first", "second")
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `restore protects translation files and finished names in every language`(type: StoredType) = runTest {
        val old = insert(type, "/old")
        val files = folder()
        val checking = folder()
        val urls = setOf("/changed", "/old", "/finished", "/page")
        checking.untranslatedAddresses(old.owner, urls) shouldBe urls
        files.write(old, "fr", mapOf("key" to "paid"))
        files.finish(old.copy(chapterUrl = "/finished"), "en", "One")
        files.writePage(old.copy(chapterUrl = "/page"), "es", 1, "key", byteArrayOf(1)) { true }
        checking.untranslatedAddresses(old.owner, urls) shouldBe setOf("/changed")
        files.finish(old.copy(chapterUrl = "/changed"), "en", "Two")
        checking.untranslatedAddresses(old.owner, urls) shouldBe emptySet()
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a verified move keeps files and finished names while a new occupant can delete only its own`(
        type: StoredType,
    ) = runTest {
        val old = insert(type, "/one")
        val files = folder()
        files.write(old, "en", mapOf("key" to "paid"))
        files.finish(old, "en", "One")
        val row = ledger.rows(type, 1).single()

        ledger.atomic { ledger.link(type, row, "/changed", null, "refresh", 10, false, false, null) }
        val moved = old.copy(chapterUrl = "/changed")
        files.read(moved, "en") shouldBe mapOf("key" to "paid")
        val other = insert(type, "/one")
        files.read(other, "en") shouldBe emptyMap()
        files.finished(listOf(other, moved), "en") shouldBe mapOf(old.chapterId to "One")
        files.write(other, "en", mapOf("other" to "different"))
        val fresh = folder()
        fresh.read(other, "en") shouldBe mapOf("other" to "different")
        fresh.delete(listOf(other)) shouldBe true
        fresh.read(moved, "en") shouldBe mapOf("key" to "paid")
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `manual link and undo preserve both editions and pages translated while linked`(type: StoredType) = runTest {
        val old = insert(type, "/one")
        val target = insert(type, "/two")
        val files = folder()
        files.writePage(old, "en", 1, "key", byteArrayOf(1)) { true }
        files.writePage(target, "en", 1, "key", byteArrayOf(2)) { true }
        val original = ledger.rows(type, 1).single { it.id == old.chapterId }
        ledger.atomic { ledger.retain(type, original, 10, confirm = true) }
        val before = ledger.rows(type, 1)
        val recovery = ledger.atomic {
            ledger.link(
                type, before.single { it.id == old.chapterId }, target.chapterUrl,
                before.single { it.id == target.chapterId }, "manual", 20, false, false, null,
            )
        }
        val moved = old.copy(chapterUrl = target.chapterUrl)
        files.readPage(moved, "en", 1, "key").keptBytes()?.single() shouldBe 1.toByte()
        files.writePage(moved, "en", 2, "key", byteArrayOf(3)) { true }
        val after = ledger.rows(type, 1)
        val move = checkNotNull(ledger.record(recovery))
        ledger.atomic {
            ledger.undo(
                type,
                after.single { it.id == old.chapterId },
                move,
                after.single { it.id == target.chapterId },
            )
            ledger.forget(recovery, move.sequence)
        }

        val fresh = folder()
        fresh.readPage(old, "en", 2, "key").keptBytes()?.single() shouldBe 3.toByte()
        fresh.readPage(target, "en", 1, "key").keptBytes()?.single() shouldBe 2.toByte()
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a deleted release cannot leave a storage binding for the next chapter with its row id`(
        type: StoredType,
    ) = runTest {
        val old = insert(type, "/one")
        val row = ledger.rows(type, 1).single()
        ledger.atomic { ledger.retain(type, row, 10, confirm = true) }
        val bindings = TranslationFileBindings(database)
        bindings.addresses()[old.cached] shouldBe "/one"

        ledger.atomic { ledger.delete(type, ledger.rows(type, 1).single()) }

        bindings.addresses() shouldBe emptyMap()
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a restored unavailable release cannot claim an active chapter's files`(type: StoredType) = runTest {
        val url = "/one"
        val fetched = Instant.fromEpochMilliseconds(1)
        val restored = when (type) {
            StoredType.MANGA -> database.chapterQueries.restoreRetained(
                1, url, "Old", null, 1.0, null, 1, JsonObject(emptyMap()), false, false,
                0, fetched, 0, null, emptyList(), 10,
            ).awaitAsOne()
            StoredType.NOVELS -> database.novel_chaptersQueries.restoreRetained(
                1, url, "Old", false, false, 0, 1.0, 1, fetched, null, "", null, 1.0, null, emptyList(), 10,
            ).awaitAsOne()
        }
        val active = insert(type, url)
        val files = folder()
        files.write(active, "en", mapOf("key" to "paid"))

        files.read(active.copy(chapterId = restored), "en") shouldBe emptyMap()
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `folder-only legacy epochs follow the original release after its old URL is reused`(
        type: StoredType,
    ) = runTest {
        val old = insert(type, "/one")
        writeOldEpochs(root, old.owner, SeriesEpochs(chapters = mapOf("/one" to "original")))
        val row = ledger.rows(type, 1).single()

        ledger.atomic { ledger.link(type, row, "/changed", null, "refresh", 10, false, false, null) }
        val _ = insert(type, "/one")

        folder().readEpochs(old.owner)?.chapters shouldBe mapOf("/changed" to "original")
    }

    @ParameterizedTest
    @CsvSource("MANGA,/latest", "NOVELS,/latest", "MANGA,/other", "NOVELS,/other")
    fun `link and undo exchange each edition's translation settings and pending answers`(
        type: StoredType,
        targetUrl: String,
    ) = runTest {
        val old = insert(type, "/latest")
        val settings = EntryTranslationSettingsRepositoryImpl(database)
        val cache = TranslationCacheRepositoryImpl(database)
        suspend fun own() = settings.settingsOf(type, listOf(1L)).getValue(1L)
        suspend fun mark(url: String, epoch: String, fix: Boolean, at: Long) {
            settings.restore(
                type,
                1,
                EntryTranslationSettings(chapterEpochs = mapOf(url to epoch), chapterFix = mapOf(url to fix)),
            )
            cache.renew(listOf(RenewedChapter(type, 1, url, "en")), at)
            cache.keepRenewed(type, 1, url, listOf(epoch))
        }
        settings.setGroupFix(type, 1, old.chapterUrl, true)
        mark(old.chapterUrl, "first", true, 5)
        ledger.atomic { ledger.retain(type, ledger.rows(type, 1).single(), 10, confirm = true) }
        val target = insert(type, targetUrl)
        val live = RenewedChapter(type, 1, targetUrl, "en")
        val editions = ledger.rows(type, 1)
        editions.single { it.id == old.chapterId }.translated shouldBe 3L
        editions.single { it.id == target.chapterId }.translated shouldBe 0L
        own().chapterFix[old.chapterUrl] shouldBe null
        own().chapterEpochs[old.chapterUrl] shouldBe null
        cache.renewedAt(live) shouldBe null
        mark(targetUrl, "second", false, 15)

        val before = ledger.rows(type, 1)
        val recovery = ledger.atomic {
            ledger.link(
                type, before.single { it.id == old.chapterId }, targetUrl,
                before.single { it.id == target.chapterId }, "manual", 20, false, false, null,
            )
        }
        own().chapterFix[targetUrl] shouldBe true
        own().chapterEpochs[targetUrl] shouldBe "first"
        cache.renewedAt(live) shouldBe 5L
        cache.renewedAmong(live, listOf("first", "second")) shouldBe setOf("first")
        settings.setChapterFix(type, 1, targetUrl, null)

        val after = ledger.rows(type, 1)
        val move = checkNotNull(ledger.record(recovery))
        ledger.atomic {
            ledger.undo(type, after.single { it.id == old.chapterId }, move, after.single { it.id == target.chapterId })
            ledger.forget(recovery, move.sequence)
        }
        own().chapterFix[targetUrl] shouldBe false
        own().chapterEpochs[targetUrl] shouldBe "second"
        own().groupFix[old.chapterUrl] shouldBe true
        cache.renewedAt(live) shouldBe 15L
        cache.renewedAmong(live, listOf("first", "second")) shouldBe setOf("second")
        ledger.rows(type, 1).single { it.id == old.chapterId }.translated shouldBe 2L
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a retained chapter sees URL edits only until another live chapter owns that URL`(type: StoredType) = runTest {
        val old = insert(type, "/latest")
        val url = old.chapterUrl
        when (type) {
            StoredType.MANGA -> {
                database.chapter_number_overrideQueries.upsertManga(1, url, 45.0, 1.0)
                database.chapter_copy_markQueries.upsertManga(1, url, 7)
            }
            StoredType.NOVELS -> {
                database.chapter_number_overrideQueries.upsertNovel(1, url, 45.0, 1.0)
                database.chapter_copy_markQueries.upsertNovel(1, url, 7)
            }
        }
        ledger.atomic { ledger.retain(type, ledger.rows(type, 1).single(), 10, confirm = true) }
        val alone = ledger.rows(type, 1).single()
        alone.correction shouldBe 45.0
        alone.group shouldBe 7L

        val live = insert(type, url)
        val rows = ledger.rows(type, 1)
        val retained = rows.single { it.id == old.chapterId }
        retained.correction shouldBe null
        retained.marked shouldBe null
        val current = rows.single { it.id == live.chapterId }
        current.correction shouldBe 45.0
        current.group shouldBe 7L
    }
}
