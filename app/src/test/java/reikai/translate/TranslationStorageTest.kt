package reikai.translate

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.local.MovedChapter
import reikai.domain.local.PendingCarries
import reikai.domain.local.PendingCarry
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.RenewedChapter
import reikai.domain.translate.RisingClock
import reikai.domain.translate.TranslationCacheRepository
import reikai.domain.translate.TranslationFilesStub
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult
import reikai.translate.engine.TranslationResult.ErrorCode

class TranslationStorageTest {

    private val chapter = TranslatedChapter(EntryId.Manga(1), 10, "0", "/s", "C", "/c")

    // What the folder was asked, in order, a move held open until [moving] completes
    private val calls = mutableListOf<String>()
    private val moving = CompletableDeferred<Unit>()

    // Chapters a write reached, the write held open until [writing] completes
    private val written = mutableSetOf<TranslatedChapter>()
    private val writing = CompletableDeferred<Unit>()

    private val files = object : TranslationFilesStub() {
        override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()

        override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>): Boolean {
            writing.await()
            written += chapter
            return true
        }

        override suspend fun move(moves: List<Pair<TranslatedChapter, TranslatedChapter>>): Boolean {
            calls += "move started"
            moving.await()
            calls += "move ended"
            return true
        }

        // Held open while [deleting] is set, as a slow folder would hold it
        var deleting: CompletableDeferred<Unit>? = null

        override suspend fun delete(chapters: List<TranslatedChapter>): Boolean {
            deleting?.await()
            calls += "delete"
            return true
        }

        // A page kept under the old key only, as an earlier build left it
        override suspend fun readPage(chapter: TranslatedChapter, to: String, index: Int, key: String) =
            if (key == "old") KeptPage.of(byteArrayOf(1)) else KeptPage.None

        override suspend fun writePage(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            bytes: ByteArray,
            isCurrent: () -> Boolean,
        ): PageWrite {
            if (!isCurrent()) return PageWrite.SUPERSEDED
            calls += "kept under $key"
            return PageWrite.KEPT
        }
    }

    private val storage = TranslationStorage(MemoryTranslationCache(), files, NoPendingCarries)

    /** The carries [moves] wait for, in their order. */
    internal class Waiting(vararg moves: MovedChapter) : PendingCarries by NoPendingCarries {
        private var rows = moves.mapIndexed { i, move -> PendingCarry(i + 1L, StoredType.MANGA, move) }

        override suspend fun all() = rows

        override suspend fun drop(carries: List<PendingCarry>) {
            rows = rows - carries.toSet()
        }
    }

    // Until its files are gone the carry still says where they are, which the next try deletes them by
    @Test
    fun `a delete that failed is made again where the chapter's files still are`() = runTest {
        val deleted = mutableListOf<Set<String>>()
        val refusing = object : TranslationFilesStub() {
            override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()

            override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = true

            override suspend fun delete(chapters: List<TranslatedChapter>): Boolean {
                deleted += chapters.mapTo(HashSet()) { it.seriesUrl }
                return deleted.size > 1
            }
        }
        val moved = TranslatedSeries.manga(1, 0L, "/new").chapter(10, "C", "/c")
        val waiting = Waiting(MovedChapter(1, "/old", "/c", 1, "/new", "/c"))
        val storage = TranslationStorage(MemoryTranslationCache(), refusing, waiting)

        repeat(2) { val _ = storage.forget(listOf(moved)) {} }

        deleted shouldBe listOf(setOf("/old", "/new"), setOf("/old", "/new"))
        waiting.all() shouldBe emptyList()
    }

    // A rename's carries bring what is kept of the series itself too, which no delete of its chapters is of
    @ParameterizedTest(name = "moved {0}")
    @ValueSource(booleans = [true, false])
    fun `a delete whose series' own texts could not be moved keeps the carries that still bring them`(moved: Boolean) =
        runTest {
            val waiting = Waiting(*RENAMED.toTypedArray())
            val storage = TranslationStorage(MemoryTranslationCache(), Moving { moved }, waiting)

            storage.forget(listOf(at("/a"), at("/b"))) {} shouldBe moved

            waiting.all().map { it.moved } shouldBe RENAMED.takeUnless { moved }.orEmpty()
        }

    /** A folder that deletes everything and answers each move by [moves]. */
    private class Moving(val moves: (List<Pair<String, String>>) -> Boolean) : TranslationFilesStub() {
        override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()

        override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = true

        override suspend fun move(moves: List<Pair<TranslatedChapter, TranslatedChapter>>) =
            moves(moves.map { (from, to) -> from.seriesUrl to to.seriesUrl })
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("carries")
    fun `a delete moves what is kept of a renamed series itself where no other carry is left to`(
        what: String,
        moves: List<MovedChapter>,
        movedNow: List<Pair<String, String>>,
    ) = runTest {
        val asked = mutableListOf<Pair<String, String>>()
        val files = Moving { asked.addAll(it) }
        val storage = TranslationStorage(MemoryTranslationCache(), files, Waiting(*moves.toTypedArray()))

        storage.forget(listOf(at("/a"), at("/b"))) {} shouldBe true

        asked shouldBe movedNow
    }

    // A delete in the middle of a carry would miss the files still on their way, which then land after it
    @Test
    fun `a delete waits for a carry under way, so it deletes what the carry brought`() = runTest {
        val move = MovedChapter(1, "/s", "/o", 1, "/s", "/c")
        val storage = TranslationStorage(MemoryTranslationCache(), files, Waiting(move))
        launch { val _ = storage.carry(StoredType.MANGA, listOf(move)) {} }
        runCurrent()
        launch { val _ = storage.forget(listOf(chapter)) {} }
        runCurrent()

        moving.complete(Unit)
        runCurrent()

        calls shouldBe listOf("move started", "move ended", "delete")
    }

    // The cache may have let them go by the next run, and a manga chapter's kept pages never ask for them again
    @Test
    fun `answers the folder refused reach it before the chapter is recorded finished`() = runTest {
        var refusing = true
        val held = mutableMapOf<String, String>()
        val refusals = object : TranslationFilesStub() {
            override suspend fun read(chapter: TranslatedChapter, to: String) = held.toMap()

            override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) =
                (!refusing).also { if (it) held += entries }

            override suspend fun finish(chapter: TranslatedChapter, to: String, name: String?) = true
        }
        val storage = TranslationStorage(MemoryTranslationCache(), refusals, NoPendingCarries)
        val session = storage.session()
        val stamp = storage.planStamp()
        session.write(chapter, "en", mapOf("a" to "A"), stamp)

        val whileRefused = session.finish(chapter, "en", "N", stamp)
        refusing = false
        val after = session.finish(chapter, "en", "N", stamp)

        (whileRefused to after) shouldBe (false to true)
        held shouldBe mapOf("a" to "A")
    }

    // A run stopped before it kept a file may have left old answers in the cache alone, so every chapter the delete
    // reaches has its old lookup retired, one the folder keeps nothing of included
    @Test
    fun `a delete retires every chapter it reaches, one with nothing kept too`() = runTest {
        val retired = mutableListOf<TranslatedChapter>()

        val _ = storage.forget(listOf(chapter), { retired += it }) {}

        retired shouldBe listOf(chapter)
    }

    // What ends a reader's tap ([AskedChapters]): marked as the delete begins, so a tap made while it runs stands
    @ParameterizedTest(name = "{0}: the chapter {1}, another {2}")
    @CsvSource("Clear, true, true", "Delete, true, false", "Translate again, false, false")
    fun `a delete is recorded for the chapters it reaches from when it begins, and Translate again never`(
        what: String,
        chapterDeleted: Boolean,
        otherDeleted: Boolean,
    ) = runTest {
        val before = storage.taps.now()
        var during = before
        when (what) {
            "Clear" -> storage.clear()
            "Delete" -> storage.forget(listOf(chapter)) { during = storage.taps.now() }
            else -> storage.renew(listOf(chapter), "en") {}
        }
        fun deletedSince(moment: Long) = listOf(chapter.key, chapter.key.copy(chapterId = 99))
            .map { storage.taps.isOverSince(it, moment) }

        deletedSince(before) shouldBe listOf(chapterDeleted, otherDeleted)
        (what == "Delete" && deletedSince(during).any { it }) shouldBe false
    }

    // A read takes no lock, so a page or a units file is read while another chapter's write is out on the folder
    private val engine = mockk<TranslationEngine>(relaxed = true)

    // As a run of the chapter under a tap that is not on it, or on it, asks its one question
    private suspend fun TranslationStorage.refusal(onChapter: Boolean = false): Unusable? {
        val tap = Tap(onChapter = onChapter)
        return session().spent(chapter, "en", tap).over(tap).refusal(engine, question())
    }

    private fun TranslationStorage.question() = "${session().placeOf(chapter)}|1\u0000key"

    private val declined = Unusable(TranslationResult.Error("no", ErrorCode.DECLINED), reply = "said")

    private suspend fun TranslationStorage.paidToNoUse(tap: Tap = Tap(), whole: Boolean = false) {
        val spent = session().spent(chapter, "en", tap)
        if (whole) spent.close(tap, ErrorCode.DECLINED)
        spent.over(tap).unusable(engine, mapOf(question() to declined))
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(
        "nothing, true",
        "a restart, true",
        "a tap on the chapter, false",
        "Delete translation, false",
        "Clear translations, false",
        "Translate again, false",
    )
    fun `what a chapter was paid for to no use is refused until it is asked for anew`(since: String, refused: Boolean) =
        runTest {
            val rows = MemoryTranslationCache()
            var storage = TranslationStorage(rows, files, NoPendingCarries)
            storage.paidToNoUse(whole = true)

            when (since) {
                "a restart" -> storage = TranslationStorage(rows, files, NoPendingCarries)
                "Delete translation" -> storage.forget(listOf(chapter)) {} shouldBe true
                "Clear translations" -> storage.clear() shouldBe true
                "Translate again" -> storage.renew(listOf(chapter), "en") {}
            }

            storage.refusal(onChapter = since == "a tap on the chapter") shouldBe declined.takeIf { refused }
            storage.isSettled(chapter, "en") shouldBe refused
            storage.isSettled(chapter, "de") shouldBe false
        }

    // Its end stands for every part of it, one nothing asked yet too, and for no other chapter of one export
    @ParameterizedTest(name = "came to its end {0}")
    @ValueSource(booleans = [true, false])
    fun `a chapter that came to its end short refuses all of itself and nothing of another`(whole: Boolean) = runTest {
        val storage = TranslationStorage(MemoryTranslationCache(), files, NoPendingCarries)
        storage.paidToNoUse(whole = whole)
        val tap = Tap(onChapter = false)
        val record = storage.session().spent(chapter, "en", tap).over(tap)
        val another = "${storage.session().placeOf(chapter.copy(chapterId = 11))}|1\u0000key"

        (record.refusal(engine, storage.question() + " unasked") != null) shouldBe whole
        record.refusal(engine, another) shouldBe null
    }

    // Asked again after a restart, it would be paid for again
    @ParameterizedTest(name = "the phone full: {0}")
    @ValueSource(booleans = [true, false])
    fun `a tap whose answer of no use cannot be kept pays for no more`(full: Boolean) = runTest {
        val rows = MemoryTranslationCache()
        val storage = TranslationStorage(rows, files, NoPendingCarries)
        val tap = Tap()
        rows.full = full

        storage.paidToNoUse(tap)

        tap.unstored shouldBe full
    }

    // As a later build may write one this build cannot read
    @Test
    fun `an answer of no use that cannot be read is still not paid for again`() = runTest {
        val rows = MemoryTranslationCache()
        TranslationStorage(rows, files, NoPendingCarries).paidToNoUse()
        rows.rows.keys.toList().forEach { rows.rows[it] = "?" }

        TranslationStorage(rows, files, NoPendingCarries).refusal() shouldBe Unusable()
    }

    // An answer that came back after the chapter was given Translate again is of the translation before it
    @Test
    fun `an answer of no use kept as Translate again came is not refused after it`() = runTest {
        val storage = TranslationStorage(MemoryTranslationCache(), files, NoPendingCarries)
        val tap = Tap()
        val question = storage.question()
        val spent = storage.session().spent(chapter, "en", tap)
        storage.renew(listOf(chapter), "en") {}

        spent.over(tap).unusable(engine, mapOf(question to declined))

        storage.refusal() shouldBe null
    }

    @Test
    fun `a read does not wait for a write under way`() = runTest {
        launch { storage.session().write(chapter, "en", mapOf("k" to "v"), Long.MAX_VALUE) }
        runCurrent()

        val read = async { storage.session().read(chapter, "en") }
        val looked = async { storage.session().get(listOf("k")) }
        runCurrent()

        read.isCompleted shouldBe true
        looked.isCompleted shouldBe true
        writing.complete(Unit)
    }

    // A page found under its key from before is kept under its new one, unless the chapter was deleted since its run
    // was planned, or the delete would be undone
    @ParameterizedTest(name = "planned {0} the delete")
    @CsvSource("before,", "after, kept under new")
    fun `a page found under its old key is kept anew only by a run planned after a delete`(
        planned: String,
        kept: String?,
    ) =
        runTest {
            val before = storage.planStamp()
            val _ = storage.forget(listOf(chapter)) {}
            val stamp = if (planned == "before") before else storage.planStamp()

            val page = storage.session().readPage(chapter, "en", 0, "new", "old", stamp)

            page.keptBytes()!!.toList() shouldBe listOf<Byte>(1)
            (calls - "delete") shouldBe listOfNotNull(kept)
        }

    // Kept anew like any page write: a run a later plan of the page replaced writes nothing, or its stale page would
    // replace the newer plan's
    @ParameterizedTest(name = "planned as {0}")
    @CsvSource("the page's newest plan, kept under new", "a plan since replaced,")
    fun `a page found under its old key is kept anew only by the page's newest plan`(plan: String, kept: String?) =
        runTest {
            val stamp = storage.planStamp()
            storage.planPages(chapter, "en", "older", stamp)
            val newest = if (plan == "a plan since replaced") "newer" else "older"
            storage.planPages(chapter, "en", newest, storage.planStamp())

            val _ = storage.session().readPage(chapter, "en", 0, "new", "old", stamp, "older")

            calls shouldBe listOfNotNull(kept)
        }

    // A plan begun while a delete runs reads what the delete leaves, so what it keeps is current; one stamped in the
    // middle of the delete could read what it was removing and put it back
    @Test
    fun `a plan begun while a delete runs takes its stamp once the delete is done`() = runTest {
        val deleting = CompletableDeferred<Unit>()
        files.deleting = deleting
        launch { val _ = storage.forget(listOf(chapter)) {} }
        runCurrent()
        val stamp = async { storage.planStamp() }
        runCurrent()

        val stampedDuring = stamp.isCompleted
        deleting.complete(Unit)
        runCurrent()

        stampedDuring shouldBe false
        storage.session().put(mapOf("k" to "v"), chapter, stamp.await()) shouldBe true
    }

    // A run translating a chapter a local move carried away keeps nothing more at the old address and is stopped, so it
    // plans again where the chapter landed
    @Test
    fun `a run planned before its chapter was carried away keeps nothing there and is stopped`() = runTest {
        moving.complete(Unit)
        val local = TranslatedSeries.local(StoredType.MANGA, 1, "/old").chapter(10, "C", "/c")
        val move = MovedChapter(1, "/old", "/c", 2, "/new", "/c")
        val storage = TranslationStorage(MemoryTranslationCache(), files, Waiting(move))
        val stamp = storage.planStamp()
        var stopped = false

        val _ = storage.carry(StoredType.MANGA, listOf(move)) { reaches ->
            stopped = reaches(local)
        }

        stopped shouldBe true
        storage.session().writePage(local, "en", 0, "k", stamp, "", byteArrayOf(1)) shouldBe PageWrite.SUPERSEDED
    }

    // Translate again deletes nothing, so a failing engine leaves the paid translation kept, but a run planned after it
    // reads only what was kept for the chapter since, so it asks anew even for a line another chapter shares
    @Test
    fun `a chapter translated again keeps its old answers and its run reads only those kept since`() = runTest {
        val cache = MemoryTranslationCache()
        val storage = TranslationStorage(cache, files, NoPendingCarries)
        cache.put(mapOf("line" to "Old", "shared" to "Sibling's"))

        val _ = storage.renew(listOf(chapter), "en") {}
        val before = storage.session().get(listOf("line", "shared"), chapter, "en")
        val _ = storage.session().put(mapOf("line" to "New"), chapter, storage.planStamp())

        (before to storage.session().get(listOf("line", "shared"), chapter, "en")) shouldBe
            (emptyMap<String, String>() to mapOf("line" to "New"))
        (cache.rows to calls) shouldBe (mapOf("line" to "New", "shared" to "Sibling's") to emptyList<String>())
    }

    // Marked under the runs it ends, never before: one still running would ask again for what is paid for already
    @ParameterizedTest(name = "the database full {0}")
    @ValueSource(booleans = [true, false])
    fun `Translate again that cannot be marked leaves the chapter's run going`(full: Boolean) = runTest {
        val rows = MemoryTranslationCache()
        val endedAtMark = mutableListOf<Boolean>()
        lateinit var storage: TranslationStorage
        var stamp = 0L
        val cache = object : TranslationCacheRepository by rows {
            override suspend fun renew(chapters: Collection<RenewedChapter>, at: Long) {
                endedAtMark += storage.isEnded(chapter, stamp)
                if (full) error("database or disk is full") else rows.renew(chapters, at)
            }
        }
        storage = TranslationStorage(cache, files, NoPendingCarries)
        stamp = storage.planStamp()
        var stopped = false

        val marked = runCatching { storage.renew(listOf(chapter), "en") { stopped = true } }.isSuccess

        listOf(marked, stopped, storage.isEnded(chapter, stamp)) shouldBe listOf(!full, !full, !full)
        endedAtMark shouldBe listOf(true)
    }

    // What a tap remembers its questions by, so each may be asked once more where the chapter was asked for anew
    @ParameterizedTest(name = "{0}: another place {1}")
    @CsvSource(
        "Translate again, true",
        "Delete, true",
        "Translate again that cannot be marked, false",
        "another chapter's Delete, false",
    )
    fun `a chapter's questions are asked at another place once it is asked for anew`(what: String, another: Boolean) =
        runTest {
            val rows = MemoryTranslationCache()
            var full = false
            val cache = object : TranslationCacheRepository by rows {
                override suspend fun renew(chapters: Collection<RenewedChapter>, at: Long) =
                    if (full) error("database or disk is full") else rows.renew(chapters, at)
            }
            val storage = TranslationStorage(cache, files, NoPendingCarries)
            // Asked for anew before, which a mark that fails leaves as it was
            storage.renew(listOf(chapter), "en") {}
            val before = storage.session().placeOf(chapter)

            when (what) {
                "Translate again" -> storage.renew(listOf(chapter), "en") {}
                "Delete" -> storage.forget(listOf(chapter)) {}
                "another chapter's Delete" -> storage.forget(listOf(chapter.copy(chapterId = 99))) {}
                else -> {
                    full = true
                    runCatching { storage.renew(listOf(chapter), "en") {} }.isSuccess shouldBe false
                }
            }

            (storage.session().placeOf(chapter) != before) shouldBe another
        }

    // One ended before stays ended, whatever a later Translate again comes to
    @Test
    fun `Translate again that cannot be marked leaves a run ended before it ended, and one since going`() = runTest {
        val rows = MemoryTranslationCache()
        var full = false
        val cache = object : TranslationCacheRepository by rows {
            override suspend fun renew(chapters: Collection<RenewedChapter>, at: Long) =
                if (full) error("database or disk is full") else rows.renew(chapters, at)
        }
        val storage = TranslationStorage(cache, files, NoPendingCarries)
        val stamp = storage.planStamp()
        storage.renew(listOf(chapter), "en") {}
        val since = storage.planStamp()
        full = true

        val _ = runCatching { storage.renew(listOf(chapter), "en") {} }

        listOf(stamp, since).map { storage.isEnded(chapter, it) } shouldBe listOf(true, false)
    }

    // Never for good: once the chapter is whole again, or deleted, its runs take every answer again, a sibling's too
    @ParameterizedTest(name = "{0}")
    @CsvSource("finished whole", "deleted")
    fun `a chapter translated again reads every answer again once it is finished or deleted`(end: String) = runTest {
        val cache = MemoryTranslationCache()
        val storage = TranslationStorage(cache, files, NoPendingCarries)
        cache.put(mapOf("shared" to "Sibling's"))
        val _ = storage.renew(listOf(chapter), "en") {}

        when (end) {
            "finished whole" -> storage.session().finish(chapter, "en", null, storage.planStamp())
            else -> storage.forget(listOf(chapter)) {}
        }

        storage.session().get(listOf("shared"), chapter, "en") shouldBe mapOf("shared" to "Sibling's")
    }

    // A page kept before Translate again, under its key or its key from before, is asked anew; one kept since is read
    @Test
    fun `a chapter translated again finds only a page kept since`() = runTest {
        val _ = storage.renew(listOf(chapter), "en") {}
        val session = storage.session()
        val before = session.readPage(chapter, "en", 0, "old").keptBytes()
        val legacy = session.readPage(chapter, "en", 0, "new", "old").keptBytes()
        val _ = session.writePage(chapter, "en", 0, "old", storage.planStamp(), "", byteArrayOf(2))

        listOf(before, legacy, session.readPage(chapter, "en", 0, "old").keptBytes()?.toList()) shouldBe
            listOf(null, null, listOf<Byte>(1))
    }

    // Chapters given Translate again together share what was kept since, so a line both hold is paid for once
    @Test
    fun `chapters translated again together read each other's new answers`() = runTest {
        val sibling = chapter.copy(chapterId = 11, chapterUrl = "/d")
        val _ = storage.renew(listOf(chapter, sibling), "en") {}

        val _ = storage.session().put(mapOf("shared" to "New"), chapter, storage.planStamp())

        storage.session().get(listOf("shared"), sibling, "en") shouldBe mapOf("shared" to "New")
    }

    // By what came first alone: in one millisecond, and with the clock set back before or after, the app restarted between
    @ParameterizedTest(name = "{0}, paid at {1}, again at {2}, paid at {3}")
    @CsvSource(
        "MANGA, 5, 5, 5",
        "MANGA, 9, 5, 5",
        "MANGA, 5, 9, 3",
        "MANGA, 9, 5, 3",
        "NOVELS, 5, 5, 5",
        "NOVELS, 9, 5, 5",
        "NOVELS, 5, 9, 3",
        "NOVELS, 9, 5, 3",
    )
    fun `Translate again tells what any chapter paid for before it from what one paid for since`(
        type: StoredType,
        before: Long,
        again: Long,
        since: Long,
    ) = runTest {
        val cache = MemoryTranslationCache()
        fun started(at: Long) = TranslationStorage(cache, files, NoPendingCarries, clock = RisingClock { at })
        val own = chapter.copy(series = if (type == StoredType.MANGA) EntryId.Manga(1) else EntryId.Novel(1))
        val sibling = own.copy(chapterId = 11, chapterUrl = "/d")
        started(before).run { session().put(mapOf("line" to "Old"), sibling, planStamp()) } shouldBe true
        started(again).renew(listOf(own), "en") {}
        val old = started(since).session().get(listOf("line"), own, "en")
        started(since).run { session().put(mapOf("line" to "New"), sibling, planStamp()) } shouldBe true

        val new = started(since).session().get(listOf("line"), own, "en")

        (old to new) shouldBe (emptyMap<String, String>() to mapOf("line" to "New"))
    }

    // A local move discards nothing: an answer a run planned before it was paid for is kept for its text, where the run
    // at the new address finds it free, though nothing more is kept at the old address; a delete still ends it
    @ParameterizedTest(name = "{0}: kept {1}")
    @CsvSource("carried away, true", "carried away and deleted, false")
    fun `an answer a run planned before its chapter was carried away is kept for its text`(
        case: String,
        kept: Boolean,
    ) =
        runTest {
            moving.complete(Unit)
            val local = TranslatedSeries.local(StoredType.MANGA, 1, "/old").chapter(10, "C", "/c")
            val cache = MemoryTranslationCache()
            val move = MovedChapter(1, "/old", "/c", 2, "/new", "/c")
            val storage = TranslationStorage(cache, files, Waiting(move))
            val stamp = storage.planStamp()
            val _ = storage.carry(StoredType.MANGA, listOf(move)) {}
            if (case == "carried away and deleted") {
                val _ = storage.forget(listOf(local)) {}
            }

            val _ = storage.session().put(mapOf("k" to "v"), local, stamp)

            ("k" in cache.rows) shouldBe kept
        }

    // A chapter given Translate again waiting on another chapter's question for the same text reads its answer, paid
    // for after the mark; one the other chapter only filed again from what it kept is old
    @ParameterizedTest(name = "{0}: read {1}")
    @CsvSource("paid, true", "filed again, false")
    fun `an answer another chapter keeps after Translate again is new to the marked chapter only if paid`(
        how: String,
        read: Boolean,
    ) = runTest {
        val sibling = chapter.copy(chapterId = 11, chapterUrl = "/d")
        val _ = storage.renew(listOf(chapter), "en") {}
        val session = storage.session()

        val _ = when (how) {
            "paid" -> session.put(mapOf("shared" to "New"), sibling, storage.planStamp())
            else -> session.refile(mapOf("shared" to "Old"), sibling, storage.planStamp())
        }

        ("shared" in session.get(listOf("shared"), chapter, "en")) shouldBe read
    }

    // The mark is the database's, so a restart keeps it: what the chapter was paid for since stays its own, and nothing it
    // held before counts, until it finishes whole
    @Test
    fun `a chapter translated again keeps its mark and its new answers through a restart`() = runTest {
        val cache = MemoryTranslationCache()
        cache.put(mapOf("old" to "Old"))
        val before = TranslationStorage(cache, files, NoPendingCarries)
        val _ = before.renew(listOf(chapter), "en") {}
        val _ = before.session().put(mapOf("new" to "New"), chapter, before.planStamp())

        val restarted = TranslationStorage(cache, files, NoPendingCarries)

        restarted.session().get(listOf("old", "new"), chapter, "en") shouldBe mapOf("new" to "New")
    }

    // The mark is the language's: read in another, the chapter takes its answers there, and finishing whole there ends
    // nothing of the first language's mark
    @Test
    fun `a chapter translated again into one language reads another as before, and keeps its mark through it`() =
        runTest {
            val cache = MemoryTranslationCache()
            val storage = TranslationStorage(cache, files, NoPendingCarries)
            cache.put(mapOf("old" to "Old"))
            val _ = storage.renew(listOf(chapter), "en") {}

            val french = storage.session().get(listOf("old"), chapter, "fr")
            val _ = storage.session().finish(chapter, "fr", null, storage.planStamp())

            (french to storage.session().get(listOf("old"), chapter, "en")) shouldBe
                (mapOf("old" to "Old") to emptyMap<String, String>())
        }

    // Each read asks the database, so one taken before a mark never stands for the chapter after it
    @Test
    fun `a chapter read before Translate again reads as marked right after it`() = runTest {
        val cache = MemoryTranslationCache()
        val storage = TranslationStorage(cache, files, NoPendingCarries)
        cache.put(mapOf("old" to "Old"))
        val before = storage.session().get(listOf("old"), chapter, "en")

        val _ = storage.renew(listOf(chapter), "en") {}

        (before to storage.session().get(listOf("old"), chapter, "en")) shouldBe
            (mapOf("old" to "Old") to emptyMap<String, String>())
    }

    // A full disk or a failed write leaves the file's old entries: the chapter keeps its mark through its finish, or they
    // would beat the answers paid since once the mark ended
    @ParameterizedTest(name = "file written {0}: still marked {1}")
    @CsvSource("true, false", "false, true")
    fun `a chapter translated again keeps its mark while its units file cannot take what was paid`(
        landed: Boolean,
        marked: Boolean,
    ) = runTest {
        val cache = MemoryTranslationCache()
        val files = object : TranslationFilesStub() {
            override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()

            override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = landed
        }
        val storage = TranslationStorage(cache, files, NoPendingCarries)
        val _ = storage.renew(listOf(chapter), "en") {}
        val stamp = storage.planStamp()

        val _ = storage.session().put(mapOf("k" to "New"), chapter, stamp)
        storage.session().write(chapter, "en", mapOf("k" to "New"), stamp)
        val _ = storage.session().finish(chapter, "en", null, stamp)

        (cache.renewedAt(RenewedChapter(StoredType.MANGA, 1, "/c", "en")) != null) shouldBe marked
    }

    // The phone is full: the folder takes what it still can, and a page that would not count as kept is not told as kept
    @Test
    fun `a chapter translated again files its answers though the database takes nothing`() = runTest {
        val cache = MemoryTranslationCache()
        val filed = mutableMapOf<String, String>()
        val files = object : TranslationFilesStub() {
            override suspend fun read(chapter: TranslatedChapter, to: String) = filed.toMap()

            override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>): Boolean {
                filed += entries
                return true
            }
        }
        val session = TranslationStorage(cache, files, NoPendingCarries).also {
            val _ = it.renew(listOf(chapter), "en") {}
        }.session()
        val stamp = Long.MAX_VALUE
        cache.full = true

        val failure = shouldThrow<TranslationFailure> { session.put(mapOf("k" to "New"), chapter, stamp) }
        session.write(chapter, "en", mapOf("k" to "New"), stamp)
        val ended = session.finish(chapter, "en", null, stamp)

        failure.code shouldBe ErrorCode.STORAGE_FAILED
        filed shouldBe mapOf("k" to "New")
        ended shouldBe false
    }

    // The units write that failed is not saved by a later one for the chapter (its name, another page): finishing files
    // every answer written since from the cache first, its own and another chapter's it read, after a restart too
    @Test
    fun `a chapter translated again files every answer written since before its mark ends`() = runTest {
        val cache = MemoryTranslationCache()
        val filed = mutableMapOf<String, String>()
        var fails = true
        val files = object : TranslationFilesStub() {
            override suspend fun read(chapter: TranslatedChapter, to: String) = filed.toMap()

            override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>): Boolean {
                if (fails && "k" in entries) return false.also { fails = false }
                filed += entries
                return true
            }
        }
        val sibling = chapter.copy(chapterId = 11, chapterUrl = "/d")
        val storage = TranslationStorage(cache, files, NoPendingCarries)
        val _ = storage.renew(listOf(chapter), "en") {}
        val stamp = storage.planStamp()
        val _ = storage.session().put(mapOf("k" to "New"), chapter, stamp)
        val _ = storage.session().put(mapOf("shared" to "Shared"), sibling, stamp)
        storage.session().write(chapter, "en", mapOf("k" to "New", "shared" to "Shared"), stamp)
        storage.session().write(chapter, "en", mapOf("name" to "Name"), stamp)

        val _ = TranslationStorage(cache, files, NoPendingCarries).session().finish(chapter, "en", null, stamp)

        filed shouldBe mapOf("name" to "Name", "k" to "New", "shared" to "Shared")
        cache.renewedAt(RenewedChapter(StoredType.MANGA, 1, "/c", "en")) shouldBe null
    }

    // A write owed to one language's file is that language's debt alone: finishing the chapter in another neither files
    // it there nor clears it
    @Test
    fun `a write owed in one language is neither filed nor cleared by finishing another`() = runTest {
        val cache = MemoryTranslationCache()
        val written = mutableListOf<Pair<String, Set<String>>>()
        val files = object : TranslationFilesStub() {
            override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()

            override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>): Boolean {
                written += to to entries.keys
                return to != "fr"
            }
        }
        val storage = TranslationStorage(cache, files, NoPendingCarries)
        val _ = storage.renew(listOf(chapter), "en") {}
        val _ = storage.renew(listOf(chapter), "fr") {}
        val stamp = storage.planStamp()
        val _ = storage.session().put(mapOf("k" to "Nouveau"), chapter, stamp)
        storage.session().write(chapter, "fr", mapOf("k" to "Nouveau"), stamp)

        val _ = storage.session().finish(chapter, "en", null, stamp)

        (
            written.filter { it.first == "en" } to
                (cache.renewedAt(RenewedChapter(StoredType.MANGA, 1, "/c", "fr")) != null)
            ) shouldBe
            (emptyList<Pair<String, Set<String>>>() to true)
    }

    // Most chapters carry no mark: what they keep records nothing, one question for the chapter rather than one per answer
    @Test
    fun `an unmarked chapter's answers record nothing as answered since a mark`() = runTest {
        var recorded = 0
        val cache = object : TranslationCacheRepository by MemoryTranslationCache() {
            override suspend fun keepRenewed(
                type: StoredType,
                entryId: Long,
                url: String,
                ids: Collection<String>,
                language: String?,
            ) {
                recorded++
            }
        }
        val storage = TranslationStorage(cache, files, NoPendingCarries)

        val _ = storage.session().put(mapOf("a" to "A", "b" to "B"), chapter, storage.planStamp())

        recorded shouldBe 0
    }

    private fun at(url: String) = chapter.copy(chapterUrl = url)

    private companion object {
        private fun move(url: String, from: String = "/old", fromOwner: Long = 1) =
            MovedChapter(fromOwner, from, url, 1, "/s", url)

        @JvmStatic
        fun carries() = listOf(
            arrayOf("both of a rename's chapters", RENAMED, listOf("/old" to "/s")),
            arrayOf("one of a rename's chapters", listOf(move("/a"), move("/c")), NONE),
            arrayOf(
                "a chapter renamed in its series",
                listOf(move("/a").copy(fromSeries = "/s", fromUrl = "/z")),
                NONE,
            ),
            arrayOf("a chapter of another series", listOf(move("/a", fromOwner = 2)), NONE),
            arrayOf(
                "two renames",
                listOf(move("/a", from = "/older").copy(toSeries = "/old"), move("/a")),
                listOf("/older" to "/old", "/old" to "/s"),
            ),
        )

        private val RENAMED = listOf(move("/a"), move("/b"))
        private val NONE = emptyList<Pair<String, String>>()
    }
}
