package reikai.data.local

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.hippo.unifile.UniFile
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.ParameterizedRobolectricTestRunner.Parameters
import reikai.data.chapter.ChapterTombstoneRepositoryImpl
import reikai.data.translate.EntryTranslationSettingsRepositoryImpl
import reikai.domain.db.PassThroughTransactions
import reikai.domain.library.StoredType
import reikai.domain.local.MovedChapter
import reikai.domain.local.MovedChapterFiles
import reikai.domain.local.SeriesRename
import reikai.domain.local.VolumeOwner
import reikai.domain.translate.MemoryTranslationCache
import reikai.source.local.localChapterUnit
import reikai.storage.FakeSafProvider
import reikai.storage.FakeSafProvider.ChildListingFault
import reikai.translate.ChapterTranslator
import reikai.translate.SeriesEpochs
import reikai.translate.SeriesTranslationSettings
import reikai.translate.TranslatedSeries
import reikai.translate.TranslationFolder
import reikai.translate.TranslationMoveCarry
import reikai.translate.TranslationRun
import reikai.translate.TranslationStorage
import reikai.translate.keptBytes
import reikai.translate.writeOldEpochs
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

/**
 * A local move's carry over a picked folder, cut at every step by one fault and then replayed by a fresh start: every
 * chapter's units, page, finished name and old epoch are where its row went, each once, whichever step it was.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class CarryFaultSweepTest(private val move: Move, private val fault: FaultKind) {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    private lateinit var driver: JdbcSqliteDriver
    private val database by lazy { DatabaseBindings.providesDatabase(driver) }

    private val translator = mockk<ChapterTranslator>(relaxed = true)
    private val runs = mockk<TranslationRun>(relaxed = true)
    private lateinit var picked: UniFile
    private val storageManager = mockk<StorageManager> { every { getTranslationsDirectory() } answers { picked } }

    // What the move starts from, made once and copied, as a sweep starts from it hundreds of times
    private lateinit var start: File

    @Before
    fun setUp() = runTest {
        FakeSafProvider.install(context, tmp.root)
        Class.forName("org.sqlite.JDBC", true, ClassLoader.getSystemClassLoader())
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        start = tmp.newFolder()
        World(start).keepStart()
    }

    @Test
    fun `a carry cut at any step loses and doubles nothing once replayed`() = runTest {
        val sweeps = fault.sweeps.map { sweep(it) }

        sweeps.any { it.first } shouldBe true
        sweeps.map { it.second } shouldBe sweeps.map { emptyMap() }
    }

    @After
    fun tearDown() {
        driver.close()
    }

    // Whether the fault struck at all, and what each step it struck at left wrong, until it is set past the last one
    private suspend fun sweep(faultAt: (Int) -> Fault): Pair<Boolean, Map<Int, Map<Place, Kept>>> {
        val wrong = sortedMapOf<Int, Map<Place, Kept>>()
        var at = 0
        do {
            val fault = faultAt(at)
            val root = tmp.newFolder()
            start.copyRecursively(root)
            val kept = World(root).carriedDespite(fault)
            root.deleteRecursively()
            if (kept != move.lands) wrong[at] = kept
            at++
        } while (fault.struck)
        return (at > 1) to wrong
    }

    /** A fault, by each way it can strike at a step. */
    enum class FaultKind(internal val sweeps: List<(Int) -> Fault>) {
        /** Before any write, or before the rows a carry held are dropped. */
        KILLED(listOf(::Killed)),

        /** A file left out of one listing, for each kind of file a carry takes. */
        HIDDEN(
            listOf(".en.json", "finished.en.json", "series.json", ".en.pages", ".webp").map { kind ->
                { Hidden(it, kind) }
            },
        ),
        RENAME_REFUSED(listOf(::RenameRefused)),
    }

    /** One thing going wrong at the step it is set to. */
    internal abstract class Fault(private val at: Int) {
        var struck = false
        private var steps = 0

        protected fun strikes(lasting: Int = 1) = (steps++ in at until at + lasting).also { if (it) struck = true }

        open fun onCall(call: String) = Unit
        open fun onListing(folder: File): ChildListingFault? = null
        open fun onCarried() = Unit
    }

    private class Killed(at: Int) : Fault(at) {
        override fun onCall(call: String) {
            if (struck || (call in WRITES && strikes())) error("killed")
        }

        override fun onCarried() {
            if (struck || strikes()) error("killed")
        }
    }

    // One reading of a folder is two queries, its files and their count
    private class Hidden(at: Int, private val kind: String) : Fault(at) {
        override fun onListing(folder: File) = folder.list().orEmpty().sorted().firstOrNull { it.endsWith(kind) }
            ?.takeIf { strikes(lasting = 2) }?.let(ChildListingFault::Without)
    }

    private class RenameRefused(at: Int) : Fault(at) {
        override fun onCall(call: String) {
            if (call == "renameDocument" && strikes()) error("refused")
        }
    }

    private inner class World(private val root: File) {
        private fun folder(): TranslationFolder {
            picked = FakeSafProvider.picked(context, root)
            return TranslationFolder(context, storageManager)
        }

        // As a fresh start of the app builds it, nothing of the last one's listings kept
        private fun moves(files: (MovedChapterFiles) -> MovedChapterFiles): LocalChapterMoveRepositoryImpl {
            val folder = folder()
            val settings =
                SeriesTranslationSettings(
                    EntryTranslationSettingsRepositoryImpl(database),
                    folder,
                    PassThroughTransactions,
                )
            val storage = TranslationStorage(MemoryTranslationCache(), folder, PendingCarriesImpl(database))
            val carry = TranslationMoveCarry(storage, settings, translator, runs)
            return LocalChapterMoveRepositoryImpl(database, ChapterTombstoneRepositoryImpl(database), files(carry))
        }

        suspend fun carriedDespite(fault: Fault): Map<Place, Kept> {
            addRows()
            move.run(moves { MovedChapterFiles { _, _ -> false } })
            FakeSafProvider.onCall = { call, _ -> fault.onCall(call) }
            FakeSafProvider.listingFault = fault::onListing
            moves { carry ->
                MovedChapterFiles { type, moved: List<MovedChapter> ->
                    carry.carry(type, moved).also { if (it || fault is Killed) fault.onCarried() }
                }
            }.replayCarries()
            FakeSafProvider.onCall = null
            FakeSafProvider.listingFault = null

            moves { it }.replayCarries()

            check(database.local_moveQueries.pendingCarries().awaitAsList().isEmpty()) { "The replay carried not all" }
            val folder = folder()
            return (move.starts.keys + move.lands.keys).associateWith { folder.kept(it) }.filterValues { it != Kept() }
        }

        private suspend fun addRows() {
            TABLES.forEach { exec("DELETE FROM $it") }
            listOf(1L to "A", 2L to "B").forEach { (id, url) ->
                exec(
                    "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, state_initialized, " +
                        "user_reader_flags, user_chapter_flags, state_cover_last_modified, user_favorite_at, " +
                        "remote_update_strategy, state_chapter_fetch_interval, user_notes, remote_memo) VALUES " +
                        "($id, 0, '$url', '$url', 0, 1, 0, 0, 0, 1, 0, 0, '', '{}')",
                )
            }
            move.starts.keys.filter { it.series == "B" }.forEach {
                exec(
                    "INSERT INTO chapter(manga_id, remote_url, remote_name, remote_scanlator, user_read, " +
                        "user_bookmark, user_last_page_read, remote_chapter_number, remote_order, state_date_fetch, " +
                        "remote_date_upload, remote_memo) VALUES (2, '${it.url}', 'C', NULL, 1, 0, 0, 1.0, 0, 0, 0, '{}')",
                )
            }
        }

        suspend fun keepStart() {
            move.starts.entries.groupBy { it.key.owner }.forEach { (series, chapters) ->
                writeOldEpochs(root, series, SeriesEpochs(chapters = chapters.associate { it.key.url to it.value }))
            }
            val folder = folder()
            move.starts.forEach { (place, text) ->
                folder.write(place.chapter, TO, mapOf(text to text)) shouldBe true
                val _ = folder.writePage(place.chapter, TO, 0, text, text.encodeToByteArray()) { true }
                folder.finish(place.chapter, TO, text) shouldBe true
            }
        }

        private suspend fun exec(sql: String) {
            val _ = driver.execute(null, sql, 0).await()
        }

        private suspend fun TranslationFolder.kept(place: Place): Kept {
            val epochs = readEpochs(place.owner)!!
            return Kept(
                units = read(place.chapter, TO)!!.keys,
                pages = move.starts.values
                    .filter { readPage(place.chapter, TO, 0, it).keptBytes()?.decodeToString() == it }.toSet(),
                name = finished(listOf(place.chapter), TO)!![0L],
                epoch = epochs.chapters[place.url],
                keyedAs = epochs.keyedAs[place.url],
            )
        }
    }

    data class Place(val series: String, val url: String) {
        val owner get() = TranslatedSeries.manga(if (series == "A") 1 else 2, 0L, series)
        val chapter get() = owner.chapter(0L, "C", url)
    }

    /** What one chapter's address holds. */
    data class Kept(
        val units: Set<String> = emptySet(),
        val pages: Set<String> = emptySet(),
        val name: String? = null,
        val epoch: String? = null,
        val keyedAs: String? = null,
    )

    /** What each address [starts] with, by the one text everything of its chapter reads, and what it [lands] with. */
    enum class Move(
        val run: suspend LocalChapterMoveRepositoryImpl.() -> Unit,
        val starts: Map<Place, String>,
        val lands: Map<Place, Kept>,
    ) {
        // Every move after the first waits for one before it, starting or landing where that one started or landed
        SHIFTED(
            {
                rename("B", "2" to "3")
                rename("B", "1" to "2")
            },
            mapOf(at("1") to "one", at("2") to "two"),
            mapOf(at("2") to whole("one"), at("3") to whole("two")),
        ),
        SWAPPED(
            {
                rename("B", "1" to "9")
                rename("B", "2" to "1")
                rename("B", "9" to "2")
            },
            mapOf(at("1") to "one", at("2") to "two"),
            mapOf(at("2") to whole("one"), at("1") to whole("two")),
        ),
        MOVED_TWICE(
            {
                rename("B", "1" to "2")
                rename("B", "2" to "3")
                rename("B", "5" to "1")
            },
            mapOf(at("1") to "one", at("5") to "five"),
            mapOf(at("3") to whole("one"), at("1") to whole("five")),
        ),
        SERIES_RENAMED(
            { rename("Bee", "1" to "7", "2" to "8") },
            mapOf(at("1") to "one", at("2") to "two", at("4") to "four"),
            mapOf(
                Place("Bee", "7") to whole("one", "B"),
                Place("Bee", "8") to whole("two", "B"),
                Place("Bee", "4") to whole("four", "B"),
            ),
        ),

        // Onto what the series it joins already keeps at the address, whose own name and epoch stay
        JOINED(
            {
                val owner = VolumeOwner("B", VolumeOwner.WHOLE, "A")
                regroup(TYPE, mapOf("A" to 1, "B" to 2), emptyList(), listOf(owner), emptyList(), ::localChapterUnit)
            },
            mapOf(at("B/1") to "one", at("B/2") to "two", Place("A", "B/1") to "held"),
            mapOf(
                Place("A", "B/1") to Kept(setOf("one", "held"), setOf("one", "held"), "held", "held", "B"),
                Place("A", "B/2") to whole("two", "B"),
            ),
        ),
    }

    companion object {
        private const val TO = "en"
        private val TYPE = StoredType.MANGA
        private val WRITES = setOf("createDocument", "renameDocument", "deleteDocument", "openDocument")
        private val TABLES = listOf(
            "chapter",
            "manga",
            "manga_chapter_tombstone",
            "translation_chapter",
            "local_volume_owner",
            "local_move_pending",
        )

        private fun at(url: String) = Place("B", url)

        private fun whole(text: String, keyedAs: String? = null) = Kept(setOf(text), setOf(text), text, text, keyedAs)

        private suspend fun LocalChapterMoveRepositoryImpl.rename(to: String, vararg urls: Pair<String, String>) =
            rename(TYPE, SeriesRename(2, "B", to, emptyMap())) { urls.toMap()[it] ?: it }

        @JvmStatic
        @Parameters(name = "{0}, {1}")
        fun cases() = Move.entries.flatMap { move ->
            // The others list a folder as one of these two does: the same one at both ends, or two
            val listed = listOf(FaultKind.HIDDEN).filter { move == Move.SHIFTED || move == Move.JOINED }
            (listOf(FaultKind.KILLED, FaultKind.RENAME_REFUSED) + listed).map { arrayOf<Any>(move, it) }
        }
    }
}
