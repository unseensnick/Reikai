@file:OptIn(EngineTransport::class)

package reikai.translate

import android.media.MediaScannerConnection
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.hippo.unifile.UniFile
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.translate.EntryTranslationSettingsRepositoryImpl
import reikai.data.translate.TranslationCacheRepositoryImpl
import reikai.domain.db.PassThroughTransactions
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.NoPendingCarries
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationResult
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

/**
 * What a build that keyed answers by series, address and epoch left behind, in its database, its cache and its storage
 * folder, is found by this one and kept under the keys made from what is sent, for both content types, so an upgrade
 * pays for nothing again and the next read needs no old key.
 */
class LegacyAnswersTest {

    @TempDir
    lateinit var root: File

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database

    @BeforeEach
    fun setUp() = runTest {
        stubUniFileStatics()
        mockkStatic(MediaScannerConnection::class)
        every { MediaScannerConnection.scanFile(any(), any(), any(), any()) } just Runs
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        database = DatabaseBindings.providesDatabase(driver)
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
        return TranslationFolder(context = mockk(), storageManager = storage)
    }

    private val requests = mutableListOf<List<String>>()

    private val engine = mockk<TranslationEngine>(relaxed = true) {
        every { tags } returns TagHandling.AS_WRITTEN
        every { takesPrompt } returns false
        every { chargesPerUse } returns false
        every { name } returns "Engine"
        coEvery { translate(any()) } answers {
            requests += firstArg<reikai.translate.engine.TranslationRequest>().texts
            TranslationResult.Success(requests.last().map { "EN $it" })
        }
    }

    private suspend fun exec(sql: String) = driver.execute(null, sql, 0).await()

    @ParameterizedTest(name = "{0}")
    @EnumSource(Type::class)
    fun `answers stored before keys were made from what is sent are found, and filed under their new keys`(type: Type) =
        runTest {
            val _ = exec(type.seed)
            val chapter = type.owner.chapter(10, "C", "/c1")
            val folder = folder()
            // As that build left them: the epochs in the database and in the folder, a units file and a cache row
            val _ = exec("INSERT INTO translation_series(content_type, entry_id, epoch) VALUES (${type.db}, 1, 's')")
            val _ = exec(
                "INSERT INTO translation_chapter(content_type, entry_id, chapter_url, epoch) " +
                    "VALUES (${type.db}, 1, '/c1', 'c')",
            )
            writeOldEpochs(root, type.owner, SeriesEpochs("s", mapOf("/c1" to "c")))
            val then = spec(chapter).copy(legacyEpoch = "s/c")
            folder.write(chapter, TO, mapOf(ChapterTranslator.legacyKey(then, FIRST)!! to "Kept first"))
            val cached = ChapterTranslator.legacyKey(then, SECOND)!!
            val _ =
                exec(
                    "INSERT INTO translation_segment(key, translation, bytes, last_used) VALUES ('$cached', 'Kept', 1, 0)",
                )
            val cache = TranslationCacheRepositoryImpl(database)
            val storage = TranslationStorage(cache, folder, NoPendingCarries)
            val settings = SeriesTranslationSettings(
                EntryTranslationSettingsRepositoryImpl(database),
                folder,
                PassThroughTransactions,
            )

            val matched = settings.matched(type.owner, storage::planStamp) as SeriesTranslationSettings.Matched.Read
            val planned = spec(chapter).copy(
                legacyEpoch = SeriesTranslationSettings.legacyEpochOf(matched.legacy, chapter.chapterUrl),
                stamp = matched.stamp,
            )
            val result = ChapterTranslator(
                this,
                storage,
                FakeGlossaryRepository(),
                EchoedAnswers {
                    null
                },
                PaidRequests(),
            )
                .translate(planned, TranslationCaller(Consent.FREE) { true })

            requests shouldBe emptyList()
            result.translations shouldBe mapOf(FIRST to "Kept first", SECOND to "Kept")
            folder().read(chapter, TO).orEmpty().filterKeys { it in newKeys(planned) } shouldBe
                mapOf(
                    ChapterTranslator.unitKey(planned, FIRST) to "Kept first",
                    ChapterTranslator.unitKey(planned, SECOND) to "Kept",
                )
        }

    // A manga's pages and read records are files named by their key, which hold no text to re-key them by
    @ParameterizedTest(name = "{0}")
    @EnumSource(Kept::class)
    fun `a page kept under its old key is found and kept under its new one in its place`(kept: Kept) = runTest {
        val chapter = Type.MANGA.owner.chapter(10, "C", "/c1")
        val _ = kept.write(folder(), chapter, "old")
        val storage = TranslationStorage(TranslationCacheRepositoryImpl(database), folder(), NoPendingCarries)

        val found = kept.read(storage.session(), chapter, "new", "old")

        found.keptBytes()?.toList() shouldBe PAGE.toList()
        kept.readFiles(folder(), chapter, "new").keptBytes()?.toList() shouldBe PAGE.toList()
        kept.readFiles(folder(), chapter, "old") shouldBe KeptPage.None
    }

    private fun newKeys(spec: ChapterJobSpec) = spec.units.map { ChapterTranslator.unitKey(spec, it) }.toSet()

    private fun spec(chapter: TranslatedChapter) =
        ChapterJobSpec(chapter, listOf(FIRST, SECOND), engine, engineKey = "engine", from = "ko", to = TO)

    enum class Type(val owner: TranslatedSeries, val db: Int, val seed: String) {
        MANGA(
            TranslatedSeries.manga(1, 7L, "/s"),
            0,
            "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, state_initialized, " +
                "user_reader_flags, user_chapter_flags, state_cover_last_modified, user_favorite_at, " +
                "remote_update_strategy, state_chapter_fetch_interval, user_notes, remote_memo) VALUES " +
                "(1, 7, '/s', 'S', 0, 1, 0, 0, 0, 1, 0, 0, '', '{}')",
        ),
        NOVEL(
            TranslatedSeries.novel(1, "src", "/s"),
            1,
            "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                "VALUES (1, 'src', '/s', 'S', 0, 0, 0, 0)",
        ),
    }

    enum class Kept(
        val write: suspend (TranslationFolder, TranslatedChapter, String) -> PageWrite,
        val read: suspend (TranslationStorage.Session, TranslatedChapter, String, String) -> KeptPage,
        val readFiles: suspend (TranslationFolder, TranslatedChapter, String) -> KeptPage,
    ) {
        PAGE_FILE(
            { folder, chapter, key -> folder.writePage(chapter, TO, 0, key, PAGE) { true } },
            { session, chapter, key, old -> session.readPage(chapter, TO, 0, key, old, Long.MAX_VALUE) },
            { folder, chapter, key -> folder.readPage(chapter, TO, 0, key) },
        ),
        READ_RECORD(
            { folder, chapter, key -> folder.writeRecord(chapter, TO, 0, key, PAGE) { true } },
            { session, chapter, key, old -> session.readRecord(chapter, TO, 0, key, old, Long.MAX_VALUE) },
            { folder, chapter, key -> folder.readRecord(chapter, TO, 0, key) },
        ),
    }

    private companion object {
        const val TO = "en"
        const val FIRST = "첫째"
        const val SECOND = "둘째"
        val PAGE = byteArrayOf(1, 2, 3)
    }
}
