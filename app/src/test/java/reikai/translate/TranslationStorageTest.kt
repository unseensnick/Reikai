package reikai.translate

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.local.MovedChapter
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.RenewedChapter
import reikai.domain.translate.TranslationCacheRepository
import reikai.domain.translate.TranslationFilesStub
import reikai.translate.engine.TranslationFailure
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

    // A delete in the middle of a carry would miss the files still on their way, which then land after it
    @Test
    fun `a delete waits for a carry under way, so it deletes what the carry brought`() = runTest {
        val move = MovedChapter(1, "/old", "/c", 1, "/s", "/c")
        launch { val _ = storage.carry(StoredType.MANGA, listOf(move)) {} }
        runCurrent()
        launch { val _ = storage.forget(listOf(chapter)) {} }
        runCurrent()

        moving.complete(Unit)
        runCurrent()

        calls shouldBe listOf("move started", "move ended", "delete")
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
        val before = storage.deletions.now()
        var during = before
        when (what) {
            "Clear" -> storage.clear()
            "Delete" -> storage.forget(listOf(chapter)) { during = storage.deletions.now() }
            else -> storage.renew(listOf(chapter), "en") {}
        }
        fun deletedSince(moment: Long) = listOf(chapter.key, chapter.key.copy(chapterId = 99))
            .map { storage.deletions.isDeletedSince(it, moment) }

        deletedSince(before) shouldBe listOf(chapterDeleted, otherDeleted)
        (what == "Delete" && deletedSince(during).any { it }) shouldBe false
    }

    // A read takes no lock, so a page or a units file is read while another chapter's write is out on the folder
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
        val stamp = storage.planStamp()
        var stopped = false

        val _ = storage.carry(StoredType.MANGA, listOf(MovedChapter(1, "/old", "/c", 2, "/new", "/c"))) { reaches ->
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
            val storage = TranslationStorage(cache, files, NoPendingCarries)
            val stamp = storage.planStamp()
            val _ = storage.carry(StoredType.MANGA, listOf(MovedChapter(1, "/old", "/c", 2, "/new", "/c"))) {}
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
}
