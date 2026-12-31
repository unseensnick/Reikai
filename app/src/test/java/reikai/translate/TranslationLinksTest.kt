package reikai.translate

import android.media.MediaScannerConnection
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.hippo.unifile.UniFile
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.clearAllMocks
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
import org.junit.jupiter.params.provider.ValueSource
import reikai.data.chapter.ReleaseLedger
import reikai.data.translate.TranslationFileBindings
import reikai.domain.chapter.ChapterSyncConformanceTest
import reikai.domain.library.StoredType
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import kotlin.random.Random
import kotlin.time.Instant

class TranslationLinksTest {

    @TempDir
    lateinit var root: File

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database
    private var ledgerOf: ReleaseLedger? = null
    private val ledger get() = ledgerOf ?: ReleaseLedger(database).also { ledgerOf = it }

    @BeforeEach
    fun setUp() = runTest {
        stubUniFileStatics()
        mockkStatic(MediaScannerConnection::class)
        every { MediaScannerConnection.scanFile(any(), any(), any(), any()) } just Runs
        open()
    }

    private suspend fun open() {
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

    // One of each a test, as a stand-in keeps every call made to it
    private val changes = MutableSharedFlow<Unit>()
    private val storage by lazy {
        mockk<StorageManager> {
            every { getTranslationsDirectory() } answers { UniFile.fromFile(root) }
            every { changes } returns this@TranslationLinksTest.changes
        }
    }
    private val context = mockk<android.content.Context>()

    private fun folder() = TranslationFolder(context, storage, TranslationFileBindings(database), due)

    private suspend fun insert(type: StoredType, url: String, name: String): TranslatedChapter {
        val fetched = Instant.fromEpochMilliseconds(1)
        return when (type) {
            StoredType.MANGA -> {
                val id = database.chapterQueries.insertReturningId(
                    1, url, name, null, 1.0, null, 1,
                    JsonObject(
                        emptyMap(),
                    ),
                    false, false, 0, fetched, 0, null, emptyList(),
                ).awaitAsOne()
                TranslatedSeries.manga(1, 1, "u").chapter(id, name, url)
            }
            StoredType.NOVELS -> {
                database.novel_chaptersQueries.insert(
                    1, url, name, false, false, 0, 1.0, 1, fetched, null, "", null, 1.0, null, emptyList(),
                )
                val id = database.novel_chaptersQueries.selectLastInsertedRowId().awaitAsOne()
                TranslatedSeries.novel(1, "1", "u").chapter(id, name, url)
            }
        }
    }

    private fun series(type: StoredType) = when (type) {
        StoredType.MANGA -> TranslatedSeries.manga(1, 1, "u")
        StoredType.NOVELS -> TranslatedSeries.novel(1, "1", "u")
    }

    // Everything a chapter keeps: units, a page, a finished mark, a bought name
    private suspend fun keep(files: TranslationFolder, chapter: TranslatedChapter, text: String) {
        files.write(chapter, "en", mapOf(text to text)) shouldBe true
        files.writePage(chapter, "en", 1, text, byteArrayOf(1)) { true } shouldBe PageWrite.KEPT
        val _ = files.finish(chapter, "en", text)
        files.writeNames(mapOf(chapter to listOf(NameAnswer("n$text", text, text, 1, apart = true))), "en") shouldBe
            true
    }

    private suspend fun kept(files: TranslationFolder, chapter: TranslatedChapter, among: List<String>) = listOf(
        files.read(chapter, "en")!!.keys.sorted(),
        among.filter { files.readPage(chapter, "en", 1, it).keptBytes() != null }.sorted(),
        files.finished(listOf(chapter), "en")!!.values.toList(),
        files.readNames(listOf(chapter), "en", afresh = true)!!.own.values.flatMap { it.keys }
            .map { it.removePrefix("n") }.sorted(),
    )

    private fun whole(text: String?) = List(4) { listOfNotNull(text) }

    private suspend fun link(type: StoredType, id: Long, url: String) {
        val row = ledger.rows(type, 1).single { it.id == id }
        val _ = changed(type) { ledger.atomic { ledger.link(type, row, url, null, "refresh", 10, false, false, null) } }
    }

    private var store = EmittingPreferenceStore()
    private var due = TranslationLinksDue(store)

    private fun links(files: TranslationFolder = folder()) = TranslationLinks(
        files,
        TranslationFileBindings(database),
        due,
    )

    // What a refresh, a link by hand, an Undo or a removal does, as the app wires each
    private suspend fun <T> changed(type: StoredType, change: suspend () -> T): T = links().around(type, 1, change)

    // An empty database and settings, as a reinstall or a second phone has, given the same listing in another order
    private suspend fun another(type: StoredType, vararg listed: Pair<String, String>): List<TranslatedChapter> {
        driver.close()
        ledgerOf = null
        open()
        store = EmittingPreferenceStore()
        due = TranslationLinksDue(store)
        return changed(type) { listed.map { (url, name) -> insert(type, url, name) } }
    }

    private suspend fun park(type: StoredType, url: String) = changed(type) {
        val row = ledger.rows(type, 1).single { it.url == url && it.since == null }
        ledger.atomic { ledger.retain(type, row, 10, confirm = true) }
    }

    // A chapter whose files stay at /one while it is at /two, and another put at /one
    private suspend fun movedAndReplaced(type: StoredType, isReplaced: Boolean = true) {
        val old = insert(type, "/one", "A")
        keep(folder(), old, "A")
        link(type, old.chapterId, "/two")
        if (isReplaced) keep(folder(), changed(type) { insert(type, "/one", "B") }, "B")
    }

    private suspend fun shouldFindEach(type: StoredType) {
        val (one, two) = another(type, "/one" to "B", "/two" to "A")
        kept(folder(), two, both) shouldBe whole("A")
        kept(folder(), one, both) shouldBe whole("B")
    }

    private fun lists() = root.walk().filter { it.name.startsWith("links.") }.toList()

    private val both = listOf("A", "B")

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `after a reinstall the moved chapter and the one at its old link each find their own`(type: StoredType) =
        runTest {
            movedAndReplaced(type)
            shouldFindEach(type)
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an untranslated chapter at the old link does not take the moved one's`(type: StoredType) = runTest {
        val old = insert(type, "/one", "A")
        keep(folder(), old, "A")
        link(type, old.chapterId, "/two")
        val (one, two) = another(type, "/one" to "B", "/two" to "A")
        kept(folder(), two, both) shouldBe whole("A")
        kept(folder(), one, both) shouldBe whole(null)
    }

    // The series had no folder to say so in when the link changed
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a chapter first translated after its link changed is listed at the next start`(type: StoredType) = runTest {
        val old = insert(type, "/one", "A")
        link(type, old.chapterId, "/two")
        keep(folder(), old.copy(chapterUrl = "/two"), "A")
        links().resume()
        val (one, two) = another(type, "/one" to "B", "/two" to "A")
        kept(folder(), two, both) shouldBe whole("A")
        kept(folder(), one, both) shouldBe whole(null)
    }

    // An older version bound files and wrote no list
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `what an older version already bound is listed at the first start`(type: StoredType) = runTest {
        movedAndReplaced(type)
        lists().forEach { it.delete() }
        store = EmittingPreferenceStore()
        due = TranslationLinksDue(store)
        links().resume()
        shouldFindEach(type)
    }

    // The database knows another by its row; the lists know it by its name
    @ParameterizedTest
    @CsvSource("MANGA,true", "NOVELS,true", "MANGA,false", "NOVELS,false")
    fun `a removed chapter's translation waits for it and goes to no other`(type: StoredType, reinstalled: Boolean) =
        runTest {
            suspend fun gone() {
                keep(folder(), changed(type) { insert(type, "/one", "A") }, "A")
                park(type, "/one")
                if (reinstalled) {
                    val _ = another(type)
                } else {
                    // Its record expired
                    changed(type) { ledger.atomic { ledger.delete(type, ledger.rows(type, 1).single()) } }
                }
            }
            gone()
            val other = changed(type) { insert(type, "/one", "B") }
            kept(folder(), other, both) shouldBe whole(null)
            keep(folder(), other, "B")
            val again = another(type, "/one" to "B").single()
            kept(folder(), again, both) shouldBe whole("B")

            root.listFiles()?.forEach { it.deleteRecursively() }
            val _ = another(type)
            gone()
            val back = changed(type) { insert(type, "/one", "A") }
            kept(folder(), back, both) shouldBe whole("A")

            // Back with a subtitle the source gave it meanwhile
            root.listFiles()?.forEach { it.deleteRecursively() }
            val _ = another(type)
            keep(folder(), changed(type) { insert(type, "/one", "Chapter 10") }, "A")
            park(type, "/one")
            val titled = another(type, "/one" to "Chapter 10: Dawn").single()
            kept(folder(), titled, both) shouldBe whole("A")
        }

    // A was removed from /one, B came there with files of its own and went on: A's still stand where the next one looks
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a new chapter at a link another left takes nothing of the one before it`(type: StoredType) = runTest {
        keep(folder(), changed(type) { insert(type, "/one", "A") }, "A")
        park(type, "/one")
        val moving = changed(type) { insert(type, "/one", "B") }
        keep(folder(), moving, "B")
        val _ = another(type, "/one" to "B")
        link(type, ledger.rows(type, 1).single().id, "/two")

        val new = changed(type) { insert(type, "/one", "C") }
        kept(folder(), new, both) shouldBe whole(null)
        kept(folder(), moving.copy(chapterId = ledger.rows(type, 1).first { it.url == "/two" }.id), both) shouldBe
            whole("B")
    }

    // An abandoned device's list still names a link whose chapter has since gone back, said by a clock far ahead
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a newer list outlives an older device's`(type: StoredType) = runTest {
        val old = insert(type, "/one", "A")
        keep(folder(), old, "A")
        link(type, old.chapterId, "/two")
        lists().single().run { writeText(readText().replace(Regex("\"at\":\\d+"), "\"at\":99999999999999")) }
        val back = another(type, "/two" to "A").single()
        link(type, back.chapterId, "/one")
        keep(folder(), changed(type) { insert(type, "/two", "B") }, "B")

        val (one, two) = another(type, "/one" to "A", "/two" to "B")
        kept(folder(), one, both) shouldBe whole("A")
        kept(folder(), two, both) shouldBe whole("B")
    }

    // The second phone last heard of A at /two; since then A went back and another took /two
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a phone left behind says nothing against what came since`(type: StoredType) = runTest {
        val old = insert(type, "/one", "A")
        keep(folder(), old, "A")
        link(type, old.chapterId, "/two")
        val back = another(type, "/two" to "A").single()
        link(type, back.chapterId, "/one")
        keep(folder(), changed(type) { insert(type, "/two", "B") }, "B")

        // Bound before it kept lists, with none of its own
        val _ = another(type)
        val behind = insert(type, "/one", "A")
        val row = ledger.rows(type, 1).single { it.id == behind.chapterId }
        ledger.atomic { ledger.link(type, row, "/two", null, "refresh", 10, false, false, null) }
        links().resume()

        val (one, two) = another(type, "/one" to "A", "/two" to "B")
        kept(folder(), one, both) shouldBe whole("A")
        kept(folder(), two, both) shouldBe whole("B")
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a device that knows the chapter keeps its own and takes only the new one's`(type: StoredType) = runTest {
        movedAndReplaced(type)
        // A second phone that added the series before, then refreshes
        val _ = another(type)
        val known = insert(type, "/one", "A")
        link(type, known.chapterId, "/two")
        val new = changed(type) { insert(type, "/one", "B") }
        kept(folder(), known.copy(chapterUrl = "/two"), both) shouldBe whole("A")
        kept(folder(), new, both) shouldBe whole("B")
    }

    // A list cut short by a sync under way: nothing is said against it, and the next start finds it whole
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a list that cannot be read is read at the next start`(type: StoredType) = runTest {
        movedAndReplaced(type)
        val list = lists().single()
        val text = list.readText()
        list.writeText(text.dropLast(5))
        val (one, two) = another(type, "/one" to "B", "/two" to "A")
        lists() shouldBe listOf(list)
        list.writeText(text)
        links().resume()

        kept(folder(), two, both) shouldBe whole("A")
        kept(folder(), one, both) shouldBe whole("B")
        due.all() shouldBe emptyMap()
        shouldFindEach(type)
    }

    // The process ends once the rows are written and before the lists are read
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `chapters a kill left unsettled find theirs at the next start`(type: StoredType) = runTest {
        movedAndReplaced(type)
        val _ = another(type)
        due.add(series(type).series, after = 0)
        val one = insert(type, "/one", "B")
        val two = insert(type, "/two", "A")
        links().resume()
        kept(folder(), two, both) shouldBe whole("A")
        kept(folder(), one, both) shouldBe whole("B")
    }

    // It brings A at its first link, whose files the lists give B by now; the next refresh moves A on and adds B
    @ParameterizedTest
    @CsvSource("MANGA,true", "NOVELS,true", "MANGA,false", "NOVELS,false")
    fun `a backup of before a link changed keeps each chapter's own`(type: StoredType, isReplaced: Boolean) = runTest {
        movedAndReplaced(type, isReplaced)
        val _ = another(type)
        val old = insert(type, "/one", "A")
        kept(folder(), old, both) shouldBe whole("A")

        val new = changed(type) {
            val row = ledger.rows(type, 1).single()
            ledger.atomic { ledger.link(type, row, "/two", null, "refresh", 10, false, false, null) }
            if (isReplaced) insert(type, "/one", "B") else null
        }
        kept(folder(), old.copy(chapterUrl = "/two"), both) shouldBe whole("A")
        if (new != null) {
            kept(folder(), new, both) shouldBe whole("B")
            shouldFindEach(type)
        }
    }

    // A refresh of the same run, before the start that would have taken it up
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a refresh settles the chapters an earlier one could not`(type: StoredType) = runTest {
        movedAndReplaced(type)
        val list = lists().single()
        val text = list.readText()
        list.writeText(text.dropLast(5))
        val (one, two) = another(type, "/one" to "B", "/two" to "A")
        list.writeText(text)
        val _ = changed(type) { insert(type, "/three", "C") }

        kept(folder(), two, both) shouldBe whole("A")
        kept(folder(), one, both) shouldBe whole("B")
        due.all() shouldBe emptyMap()
    }

    // The process ends once A has moved on again, with the list still naming the link it left
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a second move a kill kept from the list is told at the next start`(type: StoredType) = runTest {
        movedAndReplaced(type)
        due.add(series(type).series, after = 2)
        val row = ledger.rows(type, 1).single { it.url == "/two" }
        ledger.atomic { ledger.link(type, row, "/three", null, "refresh", 10, false, false, null) }
        links().resume()

        val (two, three) = another(type, "/two" to "C", "/three" to "A")
        kept(folder(), three, both) shouldBe whole("A")
        kept(folder(), two, both) shouldBe whole(null)
    }

    // Both syncs, through their own code
    @ParameterizedTest
    @EnumSource(ChapterSyncConformanceTest.Type::class)
    fun `a first fetch of a series finds what its chapters were paid`(sync: ChapterSyncConformanceTest.Type) = runTest {
        val type = sync.contentType
        val listed = arrayOf(
            ChapterSyncConformanceTest.Listed("/two", 2.0, name = "A"),
            ChapterSyncConformanceTest.Listed("/one", 1.0, name = "B"),
        )
        movedAndReplaced(type)
        val _ = another(type)
        val _ = sync.sync(database, *listed, translationLinks = links())
        val rows = ledger.rows(type, 1).associateBy { it.url }
        fun at(url: String) = series(type).chapter(rows.getValue(url).id, "", url)
        kept(folder(), at("/two"), both) shouldBe whole("A")
        kept(folder(), at("/one"), both) shouldBe whole("B")
    }

    // Random links, returns, removals, expiry, new chapters and reinstalls: every chapter keeps its own throughout
    @ParameterizedTest
    @ValueSource(ints = [0, 20, 40])
    fun `random histories lose and mix nothing`(first: Int) = runTest {
        for (seed in first..<first + 20) {
            val random = Random(seed)
            val type = StoredType.entries[seed % 2]
            root.listFiles()?.forEach { it.deleteRecursively() }
            val _ = another(type)
            var owned = mutableMapOf<Long, String>()
            // The last chapter gone from a link no row holds, by its name and what was kept for it
            val gone = mutableMapOf<String, Pair<String, String?>>()
            var made = 0
            val log = mutableListOf<String>()
            repeat(16) { turn ->
                // Every file call is remembered otherwise, until the heap is full
                clearAllMocks(answers = false)
                val rows = ledger.rows(type, 1)
                val live = rows.filter { it.since == null }
                val url = "/${random.nextInt(5)}"
                when (random.nextInt(8)) {
                    0, 1, 2 -> if (live.none { it.url == url }) {
                        val back = gone[url]?.takeIf { rows.none { it.url == url } && random.nextBoolean() }
                        val name = back?.first ?: "n${made++}"
                        val new = changed(type) { insert(type, url, name) }
                        gone -= url
                        log += "new ${new.chapterId} $name $url"
                        if (back != null) {
                            back.second?.let { owned[new.chapterId] = it }
                        } else if (random.nextInt(4) > 0) {
                            keep(folder(), new, "t$name")
                            owned[new.chapterId] = "t$name"
                        }
                    }
                    3 -> live.randomOrNull(random)?.let { row ->
                        log += "park ${row.id}"
                        park(type, row.url)
                    }
                    4, 5 -> rows.randomOrNull(random)?.takeIf { row -> live.none { it.url == url && it.id != row.id } }
                        ?.let {
                            log += "link ${it.id} $url"
                            link(type, it.id, url)
                            gone -= url
                        }
                    6 -> rows.filter { row -> row.since != null && rows.count { it.url == row.url } == 1 }
                        .randomOrNull(random)?.let { row ->
                            log += "expire ${row.id}"
                            changed(type) { ledger.atomic { ledger.delete(type, row) } }
                            gone[row.url] = row.name to owned.remove(row.id)
                        }
                    else -> {
                        log += "reinstall"
                        // The app was started since its folder was made
                        links().resume()
                        rows.sortedBy { it.id }.filter { row -> live.none { it.url == row.url } }
                            .forEach { gone[it.url] = it.name to owned[it.id] }
                        val texted = live.associate { it.url to owned[it.id] }
                        val listed = live.map { it.url to it.name }.shuffled(random)
                        owned = mutableMapOf()
                        another(type, *listed.toTypedArray()).forEach { chapter ->
                            texted[chapter.chapterUrl]?.let { owned[chapter.chapterId] = it }
                        }
                    }
                }
                val files = folder()
                withClue("seed $seed turn $turn: $log") {
                    ledger.rows(type, 1).forEach { row ->
                        kept(files, series(type).chapter(row.id, "", row.url), owned.values.toList()) shouldBe
                            whole(owned[row.id])
                    }
                }
            }
        }
    }
}
