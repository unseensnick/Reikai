package reikai.data.local

import android.media.MediaScannerConnection
import app.cash.sqldelight.async.coroutines.awaitAsList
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
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.data.chapter.ChapterTombstoneRepositoryImpl
import reikai.data.local.LocalChapterMoveRepositoryTest.Type
import reikai.data.translate.EntryTranslationSettingsRepositoryImpl
import reikai.data.translate.TranslationCacheRepositoryImpl
import reikai.domain.db.PassThroughTransactions
import reikai.domain.library.StoredType
import reikai.domain.local.MovedChapter
import reikai.domain.local.SeriesRename
import reikai.domain.local.VolumeOwner
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.RenewedChapter
import reikai.source.local.localChapterUnit
import reikai.translate.ChapterJobSpec
import reikai.translate.ChapterTranslator
import reikai.translate.KeptPage
import reikai.translate.NameAnswer
import reikai.translate.PageWrite
import reikai.translate.SeriesEpochs
import reikai.translate.SeriesTranslationSettings
import reikai.translate.TranslatedChapter
import reikai.translate.TranslatedSeries
import reikai.translate.TranslationFolder
import reikai.translate.TranslationMoveCarry
import reikai.translate.TranslationStorage
import reikai.translate.keptBytes
import reikai.translate.writeOldEpochs
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

/**
 * A translated local chapter is still found where every local move takes it, for both types: the storage folder keys
 * a chapter's files by its series' address and its own, so each verb that changes either must carry them.
 */
class LocalMoveTranslationCarryTest {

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

    private val folder by lazy {
        val storage = mockk<StorageManager> {
            every { getTranslationsDirectory() } returns UniFile.fromFile(root)
            every { changes } returns MutableSharedFlow()
        }
        TranslationFolder(context = mockk(), storageManager = storage)
    }

    private val cache by lazy { TranslationCacheRepositoryImpl(database) }
    private val storage by lazy { TranslationStorage(cache, folder, PendingCarriesImpl(database)) }
    private val translationSettings by lazy {
        SeriesTranslationSettings(EntryTranslationSettingsRepositoryImpl(database), folder, PassThroughTransactions)
    }

    private fun repository() =
        LocalChapterMoveRepositoryImpl(
            database,
            ChapterTombstoneRepositoryImpl(database),
            TranslationMoveCarry(storage, translationSettings, mockk(relaxed = true), mockk(relaxed = true)),
        )

    @ParameterizedTest(name = "{0}, {1}")
    @CsvSource(
        "MANGA, REGROUPED",
        "MANGA, RENAMED",
        "MANGA, ORGANIZED",
        "MANGA, MEMBER_RELINKED",
        "NOVEL, REGROUPED",
        "NOVEL, RENAMED",
        "NOVEL, ORGANIZED",
        "NOVEL, MEMBER_RELINKED",
    )
    fun `a moved chapter keeps its finished mark and kept pages where it lands`(type: Type, verb: Verb) = runTest {
        type.seed.forEach { val _ = driver.execute(null, it, 0).await() }
        val before = chapterAt(type.storedType, 2, "B", "B/c1")
        folder.finish(before, TO, "Translated name")
        val _ = folder.writePage(before, TO, 0, PAGE_KEY, PAGE) { true }

        verb.run(repository(), type.storedType)

        val after = verb.landed(type.storedType)
        folder.finished(listOf(after), TO) shouldBe mapOf(10L to "Translated name")
        folder.readPage(after, TO, 0, PAGE_KEY).keptBytes()?.toList() shouldBe PAGE.toList()
    }

    /**
     * A carried units file is read under the keys the chapter is planned with where it lands, so nothing paid for is
     * asked again, whichever address the move changed.
     */
    @ParameterizedTest(name = "{0}, {1}")
    @CsvSource(
        "MANGA, REGROUPED",
        "MANGA, RENAMED",
        "MANGA, ORGANIZED",
        "MANGA, MEMBER_RELINKED",
        "NOVEL, REGROUPED",
        "NOVEL, RENAMED",
        "NOVEL, ORGANIZED",
        "NOVEL, MEMBER_RELINKED",
    )
    fun `a moved chapter finds its stored units under the keys it is planned with where it lands`(
        type: Type,
        verb: Verb,
    ) = runTest {
        type.seed.forEach { val _ = driver.execute(null, it, 0).await() }
        val before = chapterAt(type.storedType, 2, "B", "B/c1")
        folder.write(before, TO, mapOf(ChapterTranslator.unitKey(spec(before), TEXT) to "Translated"))

        verb.run(repository(), type.storedType)

        val after = verb.landed(type.storedType)
        folder.read(after, TO).orEmpty()[ChapterTranslator.unitKey(spec(after), TEXT)] shouldBe "Translated"
    }

    // One names file holds names of several chapters, so a move takes this one's out of it and no other's
    @ParameterizedTest(name = "{0}, {1}")
    @CsvSource(
        "MANGA, REGROUPED",
        "MANGA, RENAMED",
        "MANGA, ORGANIZED",
        "MANGA, MEMBER_RELINKED",
        "NOVEL, REGROUPED",
        "NOVEL, RENAMED",
        "NOVEL, ORGANIZED",
        "NOVEL, MEMBER_RELINKED",
    )
    fun `a moved chapter's name bought from the list is found where it lands`(type: Type, verb: Verb) = runTest {
        type.seed.forEach { val _ = driver.execute(null, it, 0).await() }
        val before = chapterAt(type.storedType, 2, "B", "B/c1")
        val stays = chapterAt(type.storedType, 2, "B", "B/stays").copy(chapterId = 99)
        fun name(asked: String) = listOf(NameAnswer(asked, "Name", "key", 1, apart = true))
        folder.writeNames(mapOf(before to name("k"), stays to name("s")), TO) shouldBe true

        verb.run(repository(), type.storedType)

        val after = verb.landed(type.storedType)
        val landed = folder.readNames(listOf(after), TO, afresh = false)
        (landed?.own?.keys to landed?.byAsked?.get("k")?.single()?.answer) shouldBe (setOf(10L) to "Name")
        // Where its series is now, whose folder a rename of it whole takes along
        val left = listOf(stays, stays.copy(series = after.series, seriesUrl = after.seriesUrl))
        left.flatMap { folder.readNames(listOf(it), TO, afresh = false)?.own?.keys.orEmpty() }.toSet() shouldBe
            setOf(99L)
        database.local_moveQueries.pendingCarries().awaitAsList() shouldBe emptyList()
    }

    /**
     * A kill between the rows' commit and the files' carry, or a folder not readable yet, leaves the carry recorded with
     * the rows, and the next replay (at start) carries it; the move itself never fails for it, so its Undo is still built.
     */
    @ParameterizedTest(name = "{0}, carry {1}")
    @CsvSource("MANGA, killed", "MANGA, not readable yet", "NOVEL, killed", "NOVEL, not readable yet")
    fun `a carry cut off is replayed later and never fails the move`(type: Type, cut: String) = runTest {
        type.seed.forEach { val _ = driver.execute(null, it, 0).await() }
        val before = chapterAt(type.storedType, 2, "B", "B/c1")
        val _ = folder.writePage(before, TO, 0, PAGE_KEY, PAGE) { true }
        var cutOff = true
        val carry = TranslationMoveCarry(storage, translationSettings, mockk(relaxed = true), mockk(relaxed = true))
        val moves = LocalChapterMoveRepositoryImpl(database, ChapterTombstoneRepositoryImpl(database)) { kind, moved ->
            when {
                !cutOff -> carry.carry(kind, moved)
                cut == "killed" -> error("killed")
                else -> false
            }
        }

        Verb.RENAMED.run(moves, type.storedType)
        val after = Verb.RENAMED.landed(type.storedType)
        val stranded = folder.readPage(after, TO, 0, PAGE_KEY)
        cutOff = false
        moves.replayCarries()

        stranded shouldBe KeptPage.None
        folder.readPage(after, TO, 0, PAGE_KEY).keptBytes()?.toList() shouldBe PAGE.toList()
        database.local_moveQueries.pendingCarries().awaitAsList() shouldBe emptyList()
    }

    // A later move may start where an earlier one ends, so the carries replay in the order their moves were made
    @ParameterizedTest(name = "{0}")
    @CsvSource("MANGA", "NOVEL")
    fun `carries cut off are replayed in the order their moves were made`(type: Type) = runTest {
        type.seed.forEach { val _ = driver.execute(null, it, 0).await() }
        val _ = folder.writePage(chapterAt(type.storedType, 2, "B", "B/c1"), TO, 0, PAGE_KEY, PAGE) { true }
        var cutOff = true
        val carry = TranslationMoveCarry(storage, translationSettings, mockk(relaxed = true), mockk(relaxed = true))
        val moves = LocalChapterMoveRepositoryImpl(database, ChapterTombstoneRepositoryImpl(database)) { kind, moved ->
            !cutOff && carry.carry(kind, moved)
        }
        val back = SeriesRename(2, "Bee", "B", emptyMap())

        moves.rename(type.storedType, TO_BEE, ::toBee)
        moves.rename(type.storedType, back) { "B/" + it.substringAfter('/') }
        moves.rename(type.storedType, TO_BEE, ::toBee)
        cutOff = false
        moves.replayCarries()

        val after = Verb.RENAMED.landed(type.storedType)
        folder.readPage(after, TO, 0, PAGE_KEY).keptBytes()?.toList() shouldBe PAGE.toList()
    }

    // The delete reaches the chapter where its rows now are, so what a carry still had to bring there goes too
    @ParameterizedTest(name = "{0}")
    @CsvSource("MANGA", "NOVEL")
    fun `a chapter deleted before its carry replays keeps nothing the carry would have brought`(type: Type) = runTest {
        type.seed.forEach { val _ = driver.execute(null, it, 0).await() }
        val before = chapterAt(type.storedType, 2, "B", "B/c1")
        val _ = folder.writePage(before, TO, 0, PAGE_KEY, PAGE) { true }
        var cutOff = true
        val carry = TranslationMoveCarry(storage, translationSettings, mockk(relaxed = true), mockk(relaxed = true))
        val moves = LocalChapterMoveRepositoryImpl(database, ChapterTombstoneRepositoryImpl(database)) { kind, moved ->
            !cutOff && carry.carry(kind, moved)
        }
        moves.rename(type.storedType, TO_BEE, ::toBee)
        val after = Verb.RENAMED.landed(type.storedType)

        val _ = storage.forget(listOf(after)) {}
        cutOff = false
        moves.replayCarries()

        folder.readPage(after, TO, 0, PAGE_KEY) shouldBe KeptPage.None
        folder.readPage(before, TO, 0, PAGE_KEY) shouldBe KeptPage.None
    }

    /** Chapters kept at B under their own number, moved one after another while no move [carries]. */
    private inner class Pending(vararg val chapters: Int) {
        var carries: (List<MovedChapter>) -> Boolean = { false }
        private val carry =
            TranslationMoveCarry(storage, translationSettings, mockk(relaxed = true), mockk(relaxed = true))
        val repository =
            LocalChapterMoveRepositoryImpl(database, ChapterTombstoneRepositoryImpl(database)) { kind, moved ->
                carries(moved) && carry.carry(kind, moved)
            }

        fun at(number: Int, owner: Long = 2, series: String = "B") =
            chapterAt(StoredType.MANGA, owner, series, "$series/c$number")

        suspend fun start() {
            Type.MANGA.seed.forEach { val _ = driver.execute(null, it, 0).await() }
            chapters.filter { it != 1 }.forEach {
                val _ = driver.execute(null, Type.MANGA.unreadChapter(10L + it, 2, "B/c$it"), 0).await()
            }
            chapters.forEach { keep(at(it), "$it") }
        }

        private suspend fun keep(chapter: TranslatedChapter, text: String) {
            folder.write(chapter, TO, mapOf(text to text))
            val _ = folder.writePage(chapter, TO, 0, text, PAGE) { true }
            folder.finish(chapter, TO, text)
        }

        /** Each of [moves], "1>2" for chapter 1's address changed to 2, as a move of its own. */
        suspend fun move(moves: String) = moves.split(' ').forEach { move ->
            val (from, to) = move.split('>').map { "B/c$it" }
            repository.rename(StoredType.MANGA, SeriesRename(2, "B", "B", emptyMap())) { if (it == from) to else it }
        }

        suspend fun replay() {
            carries = { true }
            repository.replayCarries()
        }

        /** What [chapter]'s address keeps, by the text everything of a chapter reads; units, pages and name agree. */
        suspend fun kept(chapter: TranslatedChapter): String {
            val texts = chapters.map { "$it" } + "new"
            return listOf(
                folder.read(chapter, TO)!!.keys.sorted().joinToString(),
                texts.filter { folder.readPage(chapter, TO, 0, it).keptBytes() != null }.joinToString(),
                folder.finished(listOf(chapter), TO)!!.values.joinToString(),
            ).distinct().joinToString(" / ")
        }

        /** Every address of B that keeps something, "3=1" for chapter 1's translation at 3. */
        suspend fun allKept() =
            (1..9).map { it to kept(at(it)) }.filter { it.second.isNotEmpty() }.joinToString(" ") { (a, b) -> "$a=$b" }
    }

    // The chapter now at an address took it after one still on its way through left, which the delete is not of
    @ParameterizedTest(name = "{0} and {1} kept, {2}, then {3} deleted: {4}")
    @CsvSource(
        "1, 9, 1>2, 2, 9=9",
        "1, 9, 1>2 2>3, 3, 9=9",
        "1, 2, 2>3 1>2, 2, 3=2",
        "1, 2, 2>3 1>2, 3, 2=1",
        "1, 5, 1>2 2>3 5>2, 2, 3=1",
        "1, 5, 1>2 2>3 5>2, 3, 2=5",
        "1, 5, 1>2 2>3 5>2 2>7, 7, 3=1",
    )
    fun `a delete while moves wait for their carry takes the chapter's own translation alone`(
        first: Int,
        second: Int,
        moves: String,
        deleted: Int,
        kept: String,
    ) = runTest {
        val pending = Pending(first, second).also { it.start() }
        pending.move(moves)

        val _ = storage.forget(listOf(pending.at(deleted))) {}
        pending.replay()

        pending.allKept() shouldBe kept
    }

    // Until its carry holds, what an address keeps is the chapter's that left it, whichever chapter took it since
    @ParameterizedTest(name = "{0}")
    @CsvSource("page kept", "finished", "units filed")
    fun `a chapter whose address another took keeps its translation until its carry replays`(verb: String) = runTest {
        val pending = Pending(1, 2).also { it.start() }
        pending.move("2>3 1>2")
        val two = pending.at(2)
        val stamp = storage.planStamp()

        when (verb) {
            "page kept" -> storage.session().writePage(two, TO, 0, "new", stamp, "d", PAGE) shouldBe
                PageWrite.NOT_STORED
            "finished" -> storage.session().finish(two, TO, "New", stamp) shouldBe false
            else -> storage.session().write(two, TO, mapOf("new" to "New"), stamp)
        }
        pending.replay()

        pending.allKept() shouldBe "2=1 3=2"
    }

    // Chapter 5 took 1's address and left it again, all before 1 was carried away
    @Test
    fun `a run of a chapter that only passed through an address writes nothing over the first one's files`() = runTest {
        val pending = Pending(1, 5).also { it.start() }
        pending.move("1>3 5>1 1>7")
        val passed = TranslatedSeries.manga(2, 0L, "B").chapter(15L, "C", "B/c1")

        val _ = storage.session().writePage(passed, TO, 0, "new", storage.planStamp(), "d", PAGE)
        pending.replay()

        pending.allKept() shouldBe "3=1 7=5"
    }

    // A storage failure would pause the queue over a run that was only stopped
    @Test
    fun `a run stopped by a delete at an address still being left is superseded, not a storage failure`() = runTest {
        val pending = Pending(1, 5).also { it.start() }
        pending.move("1>3 5>1")
        val took = TranslatedSeries.manga(2, 0L, "B").chapter(15L, "C", "B/c1")
        val stamp = storage.planStamp()
        val _ = storage.forget(listOf(took)) {}

        storage.session().writePage(took, TO, 0, "new", stamp, "d", PAGE) shouldBe PageWrite.SUPERSEDED
    }

    // A chapter's files are found by its series' address, so a new series there meets them whatever its row
    @ParameterizedTest(name = "{0}")
    @CsvSource("page kept", "units filed", "deleted")
    fun `another series at an address left neither replaces nor deletes what is still to go`(verb: String) = runTest {
        val pending = Pending(1).also { it.start() }
        pending.repository.rename(StoredType.MANGA, TO_BEE, ::toBee)
        val new = pending.at(1, owner = 9)
        val stamp = storage.planStamp()

        when (verb) {
            "page kept" -> storage.session().writePage(new, TO, 0, "new", stamp, "d", PAGE) shouldBe
                PageWrite.NOT_STORED
            "deleted" -> storage.forget(listOf(new)) {} shouldBe true
            else -> storage.session().write(new, TO, mapOf("new" to "New"), stamp)
        }
        pending.replay()

        pending.kept(pending.at(1, series = "Bee")) shouldBe "1"
    }

    @Test
    fun `a chapter at an address being left is not told finished by the other's mark`() = runTest {
        val pending = Pending(2).also { it.start() }
        pending.move("2>3")

        storage.finished(listOf(pending.at(2)), TO) shouldBe emptyMap()
    }

    @Test
    fun `an address left is free again once everything was cleared`() = runTest {
        val pending = Pending(2).also { it.start() }
        pending.move("2>3")
        storage.clear() shouldBe true

        storage.session().writePage(pending.at(2), TO, 0, "new", storage.planStamp(), "d", PAGE) shouldBe
            PageWrite.KEPT
    }

    // The carry of A's own chapter never holds; one of A's made after it waits, as it may start where that one ends
    @Test
    fun `one series' failing carry holds back that series' alone`() = runTest {
        val pending = Pending(1).also { it.start() }
        val _ = driver.execute(null, Type.MANGA.unreadChapter(30, 1, "A/c1"), 0).await()
        pending.carries = { moved -> moved.none { it.toUrl == "A/c2" } }
        listOf("A/c1" to "A/c2", "A/c2" to "A/c3").forEach { (from, to) ->
            pending.repository.rename(StoredType.MANGA, SeriesRename(1, "A", "A", emptyMap())) {
                if (it == from) to else it
            }
        }

        pending.move("1>2")

        pending.allKept() shouldBe "2=1"
        database.local_moveQueries.pendingCarries().awaitAsList().map { it.to_url } shouldBe listOf("A/c2", "A/c3")
    }

    /** A repository whose every carry goes through [step], around the storage's own. */
    private fun carryingThrough(step: suspend (List<MovedChapter>, suspend () -> Boolean) -> Boolean) =
        TranslationMoveCarry(storage, translationSettings, mockk(relaxed = true), mockk(relaxed = true)).let { carry ->
            LocalChapterMoveRepositoryImpl(database, ChapterTombstoneRepositoryImpl(database)) { kind, moved ->
                step(moved) { carry.carry(kind, moved) }
            }
        }

    // One waiting on the storage lock through the carry takes it before the replay drops the rows
    @Test
    fun `a page the moved chapter's run writes right after its carry is superseded, not a storage failure`() = runTest {
        Type.MANGA.seed.forEach { val _ = driver.execute(null, it, 0).await() }
        val before = chapterAt(StoredType.MANGA, 2, "B", "B/c1")
        val stamp = storage.planStamp()
        var write: PageWrite? = null
        val moves = carryingThrough { _, carry ->
            carry().also { write = storage.session().writePage(before, TO, 0, PAGE_KEY, stamp, "d", PAGE) }
        }

        moves.rename(StoredType.MANGA, TO_BEE, ::toBee)

        write shouldBe PageWrite.SUPERSEDED
    }

    // Between the rows' commit and the carry, the run still writes where its own files are
    @ParameterizedTest(name = "{0}, {1}, its new series holding the chapter already: {2}")
    @CsvSource("MANGA, RENAMED, false", "NOVEL, RENAMED, false", "MANGA, REGROUPED, true", "NOVEL, REGROUPED, true")
    fun `what the moved chapter's run writes just before its carry goes with it`(
        type: Type,
        verb: Verb,
        held: Boolean,
    ) = runTest {
        val row = type.unreadChapter(30, 1, "B/c1").takeIf { held }
        (type.seed + listOfNotNull(row)).forEach { val _ = driver.execute(null, it, 0).await() }
        val before = chapterAt(type.storedType, 2, "B", "B/c1")
        val stamp = storage.planStamp()
        val session = storage.session()
        val moves = carryingThrough { _, carry ->
            session.writePage(before, TO, 0, PAGE_KEY, stamp, "d", PAGE) shouldBe PageWrite.KEPT
            session.writeRecord(before, TO, 0, PAGE_KEY, stamp, "d", PAGE) shouldBe PageWrite.KEPT
            session.write(before, TO, mapOf("unit" to "Unit"), stamp)
            session.finish(before, TO, "Name", stamp) shouldBe true
            carry()
        }

        verb.run(moves, type.storedType)

        val after = verb.landed(type.storedType)
        folder.readPage(after, TO, 0, PAGE_KEY).keptBytes()?.toList() shouldBe PAGE.toList()
        folder.readRecord(after, TO, 0, PAGE_KEY).keptBytes()?.toList() shouldBe PAGE.toList()
        folder.read(after, TO) shouldBe mapOf("unit" to "Unit")
        folder.finished(listOf(after), TO) shouldBe mapOf(10L to "Name")
    }

    // The replay read its rows before the delete or the clear dropped them
    @ParameterizedTest(name = "{0}")
    @CsvSource("delete", "clear")
    fun `a replay under way leaves what is translated after a delete or clear`(verb: String) = runTest {
        val type = StoredType.MANGA
        Type.MANGA.seed.forEach { val _ = driver.execute(null, it, 0).await() }
        val _ = driver.execute(null, Type.MANGA.unreadChapter(30, 1, "A/c1"), 0).await()
        folder.write(chapterAt(type, 2, "B", "B/c1"), TO, mapOf("old" to "Old"))
        val moved = chapterAt(type, 2, "Bee", "Bee/c1")
        // Another series that took the folder's name since
        val taker = chapterAt(type, 9, "B", "B/c1")
        var cutOff = true
        val moves = carryingThrough { rows, carry ->
            (!cutOff && carry()).also {
                if (!cutOff && rows.any { it.fromSeries == "A" }) {
                    val _ = if (verb == "clear") storage.clear() else storage.forget(listOf(moved)) {}
                    storage.session().write(taker, TO, mapOf("new" to "Paid"), storage.planStamp())
                }
            }
        }
        moves.rename(type, SeriesRename(1, "A", "A", emptyMap())) { if (it == "A/c1") "A/c2" else it }
        moves.rename(type, TO_BEE, ::toBee)
        cutOff = false

        moves.replayCarries()

        folder.read(taker, TO) shouldBe mapOf("new" to "Paid")
        folder.read(moved, TO) shouldBe emptyMap()
    }

    // A row stored for the chapter names it by its series' row and its own, so the move renames it with the chapter
    @ParameterizedTest(name = "{0}")
    @CsvSource("MANGA", "NOVEL")
    fun `a cache row stored for a moved chapter goes when the chapter's translation is deleted where it landed`(
        type: Type,
    ) = runTest {
        type.seed.forEach { val _ = driver.execute(null, it, 0).await() }
        cache.put(mapOf("answer" to "Answer"), CachedChapter(type.storedType, 2, 10))

        Verb.REGROUPED.run(repository(), type.storedType)
        val _ = storage.forget(listOf(Verb.REGROUPED.landed(type.storedType))) {}

        cache.get(listOf("answer")) shouldBe emptyMap()
    }

    /**
     * An answer stored before keys were made from what is sent is keyed by its series' address, which Combine and
     * Organize files change; the move records the address it left, in the database and the folder's copy, so the old
     * key is still found where the chapter landed, through every later move.
     */
    // Its series renewed before the upgrade (a Retranslate, an epoch of its own) keyed it apart from the series it joins
    @ParameterizedTest(name = "{0}, {1}, series epoch {2}")
    @CsvSource(
        "MANGA, REGROUPED, ''",
        "MANGA, RENAMED, ''",
        "NOVEL, REGROUPED, ''",
        "NOVEL, RENAMED, ''",
        "MANGA, REGROUPED, renewed",
        "NOVEL, RENAMED, renewed",
    )
    fun `an answer stored before keys were made from what is sent is found where its chapter was moved`(
        type: Type,
        verb: Verb,
        seriesEpoch: String,
    ) = runTest {
        type.seed.forEach { val _ = driver.execute(null, it, 0).await() }
        val dbType = if (type.storedType == StoredType.NOVELS) 1 else 0
        val _ = driver.execute(
            null,
            "INSERT INTO translation_series(content_type, entry_id, epoch) VALUES ($dbType, 2, '$seriesEpoch')",
            0,
        ).await()
        val before = chapterAt(type.storedType, 2, "B", "B/c1")
        val old = ChapterTranslator.legacyKey(spec(before).copy(legacyEpoch = seriesEpoch), TEXT)!!
        folder.write(before, TO, mapOf(old to "Paid for"))
        val settings = SeriesTranslationSettings(
            EntryTranslationSettingsRepositoryImpl(database),
            folder,
            PassThroughTransactions,
        )

        verb.run(repository(), type.storedType)
        val after = verb.landed(type.storedType)
        val legacy = settings.legacyEpochs(after.owner)!!
        val planned = spec(after).copy(
            legacyEpoch = SeriesTranslationSettings.legacyEpochOf(legacy, after.chapterUrl),
            keyedAs = legacy.keyedAs[after.chapterUrl],
        )

        folder.read(after, TO).orEmpty()[ChapterTranslator.legacyKey(planned, TEXT)] shouldBe "Paid for"
    }

    // The series it joins had Translate again before, which ends that series' own old lookup, never the one the chapter
    // carries in from where it was keyed
    @ParameterizedTest(name = "{0}")
    @CsvSource("MANGA", "NOVEL")
    fun `a chapter combined into a series translated again finds its answers from before the upgrade`(type: Type) =
        runTest {
            type.seed.forEach { val _ = driver.execute(null, it, 0).await() }
            val dbType = if (type.storedType == StoredType.NOVELS) 1 else 0
            val _ = driver.execute(
                null,
                "INSERT INTO translation_series(content_type, entry_id, epoch) VALUES ($dbType, 1, 'retired')",
                0,
            ).await()
            val before = chapterAt(type.storedType, 2, "B", "B/c1")
            val old = ChapterTranslator.legacyKey(spec(before).copy(legacyEpoch = ""), TEXT)!!
            folder.write(before, TO, mapOf(old to "Paid for"))
            val settings = SeriesTranslationSettings(
                EntryTranslationSettingsRepositoryImpl(database),
                folder,
                PassThroughTransactions,
            )

            Verb.REGROUPED.run(repository(), type.storedType)
            val after = Verb.REGROUPED.landed(type.storedType)
            val legacy = settings.legacyEpochs(after.owner)!!
            val planned = spec(after).copy(
                legacyEpoch = SeriesTranslationSettings.legacyEpochOf(legacy, after.chapterUrl),
                keyedAs = legacy.keyedAs[after.chapterUrl],
            )

            folder.read(after, TO).orEmpty()[ChapterTranslator.legacyKey(planned, TEXT)] shouldBe "Paid for"
        }

    // After Clear database the folder alone holds the epochs its files are keyed by, as a lookup reads them
    @ParameterizedTest(name = "{0}")
    @CsvSource("MANGA", "NOVEL")
    fun `a chapter moved after the database lost its epochs is keyed by the folder's`(type: Type) = runTest {
        type.seed.forEach { val _ = driver.execute(null, it, 0).await() }
        val before = chapterAt(type.storedType, 2, "B", "B/c1")
        val old = ChapterTranslator.legacyKey(spec(before).copy(legacyEpoch = "folder's"), TEXT)!!
        // Before the folder lists it, as a build that wrote it left it
        writeOldEpochs(root, before.owner, SeriesEpochs("folder's"))
        folder.write(before, TO, mapOf(old to "Paid for"))

        Verb.REGROUPED.run(repository(), type.storedType)
        val after = Verb.REGROUPED.landed(type.storedType)
        val legacy = translationSettings.legacyEpochs(after.owner)!!
        val planned = spec(after).copy(
            legacyEpoch = SeriesTranslationSettings.legacyEpochOf(legacy, after.chapterUrl),
            keyedAs = legacy.keyedAs[after.chapterUrl],
        )

        folder.read(after, TO).orEmpty()[ChapterTranslator.legacyKey(planned, TEXT)] shouldBe "Paid for"
    }

    // A chapter given Translate again is still marked where it lands, with what it was answered since, so a run there
    // asks anew what it held before and nothing it was answered since; no file time decides it, which a copy changes
    @ParameterizedTest(name = "{0}, {1}")
    @CsvSource("MANGA, REGROUPED", "MANGA, RENAMED", "NOVEL, ORGANIZED", "NOVEL, MEMBER_RELINKED")
    fun `a chapter translated again stays marked where a local move takes it`(type: Type, verb: Verb) = runTest {
        type.seed.forEach { val _ = driver.execute(null, it, 0).await() }
        val before = chapterAt(type.storedType, 2, "B", "B/c1")
        cache.renew(listOf(RenewedChapter(type.storedType, before.series.rawId, before.chapterUrl, TO)), 5)
        cache.keepRenewed(type.storedType, before.series.rawId, before.chapterUrl, listOf("p:0"))

        verb.run(repository(), type.storedType)

        val after = verb.landed(type.storedType)
        val landed = RenewedChapter(type.storedType, after.series.rawId, after.chapterUrl, TO)
        (cache.renewedAt(landed) to cache.renewedAmong(landed, listOf("p:0"))) shouldBe (5L to setOf("p:0"))
    }

    // Where it lands already holds a mark of its own, that mark stays with only what it was answered since: what the moved
    // chapter was answered under its own mark never counts as new there
    @ParameterizedTest(name = "{0}")
    @CsvSource("MANGA", "NOVEL")
    fun `a chapter carried onto one translated again brings none of its own answers into that mark`(type: Type) =
        runTest {
            type.seed.forEach { val _ = driver.execute(null, it, 0).await() }
            val before = chapterAt(type.storedType, 2, "B", "B/c1")
            val landing = Verb.REGROUPED.landed(type.storedType)
            cache.renew(
                listOf(
                    RenewedChapter(type.storedType, before.series.rawId, before.chapterUrl, TO),
                    RenewedChapter(type.storedType, landing.series.rawId, landing.chapterUrl, TO),
                ),
                5,
            )
            cache.keepRenewed(type.storedType, before.series.rawId, before.chapterUrl, listOf("p:0"))

            Verb.REGROUPED.run(repository(), type.storedType)

            val held = RenewedChapter(type.storedType, landing.series.rawId, landing.chapterUrl, TO)
            (cache.renewedAt(held) to cache.renewedAmong(held, listOf("p:0"))) shouldBe (5L to emptySet<String>())
        }

    // The database is the owner; the folder's copy is read only where the database has lost the chapter's row
    @ParameterizedTest(name = "{0}")
    @CsvSource("MANGA", "NOVEL")
    fun `a moved chapter's keyed address is read from the folder only once the database lost it`(type: Type) =
        runTest {
            type.seed.forEach { val _ = driver.execute(null, it, 0).await() }
            folder.write(chapterAt(type.storedType, 2, "B", "B/c1"), TO, mapOf("k" to "v"))
            val repository = EntryTranslationSettingsRepositoryImpl(database)
            val settings = SeriesTranslationSettings(repository, folder, PassThroughTransactions)
            Verb.REGROUPED.run(repository(), type.storedType)
            val landed = Verb.REGROUPED.landed(type.storedType).owner

            val owned = repository.settingsOf(type.storedType, listOf(1L))[1L]?.chapterKeyedAs
            val kept = settings.legacyEpochs(landed)!!.keyedAs
            val _ = driver.execute(null, "DELETE FROM translation_chapter", 0).await()
            val fromFolder = settings.legacyEpochs(landed)!!.keyedAs
            repository.retireEpochs(type.storedType, 1, listOf("B/c1"))

            owned shouldBe mapOf("B/c1" to "B")
            (kept to fromFolder) shouldBe (mapOf("B/c1" to "B") to mapOf("B/c1" to "B"))
            // Retired, it keeps the address, as the folder's copy does, so its key never flips after a reinstall
            settings.legacyEpochs(landed)!!.keyedAs shouldBe mapOf("B/c1" to "B")
        }

    enum class Verb(
        val run: suspend LocalChapterMoveRepositoryImpl.(StoredType) -> Unit,
        val landed: (StoredType) -> TranslatedChapter,
    ) {
        // Combine: series B's folder handed to series A, the chapter keeping its address
        REGROUPED(
            {
                regroup(it, mapOf("A" to 1L, "B" to 2L), emptyList(), listOf(B_IN_A), emptyList(), ::localChapterUnit)
            },
            { chapterAt(it, 1, "A", "B/c1") },
        ),

        // Relink of a renamed folder: the series and every chapter take the new folder's name
        RENAMED({ rename(it, TO_BEE, ::toBee) }, { chapterAt(it, 2, "Bee", "Bee/c1") }),

        // Organize files' rows step
        ORGANIZED(
            { organize(it, TO_BEE, emptyList(), emptyList(), {}, ::toBee) },
            { chapterAt(it, 2, "Bee", "Bee/c1") },
        ),

        // A merged group's member folder relinked: the series keeps its address, the member's chapters move
        MEMBER_RELINKED(
            { relinkMember(it, SeriesRename(2, "B", "B", emptyMap()), "M", "N") { url -> url.replace("c1", "n1") } },
            { chapterAt(it, 2, "B", "B/n1") },
        ),
    }

    private companion object {
        const val TO = "en"
        const val TEXT = "원문"
        const val PAGE_KEY = "pixels"
        val PAGE = byteArrayOf(1, 2, 3)
        val B_IN_A = VolumeOwner("B", VolumeOwner.WHOLE, "A")
        val TO_BEE = SeriesRename(2, "B", "Bee", emptyMap())

        fun toBee(url: String) = "Bee/" + url.substringAfter('/')

        fun chapterAt(type: StoredType, owner: Long, series: String, url: String): TranslatedChapter {
            val translated = when (type) {
                StoredType.MANGA -> TranslatedSeries.manga(owner, 0L, series)
                StoredType.NOVELS -> TranslatedSeries.novel(owner, "local", series)
            }
            return translated.chapter(10L, "C", url)
        }

        fun spec(chapter: TranslatedChapter) =
            ChapterJobSpec(chapter, listOf(TEXT), mockk(relaxed = true), engineKey = "engine", from = "ko", to = TO)
    }
}
