package reikai.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.local.MovedChapter
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.TranslationFilesStub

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

        override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) {
            writing.await()
            written += chapter
        }

        override suspend fun keeping(chapters: List<TranslatedChapter>) = chapters.filter { it in written }

        override suspend fun move(moves: List<Pair<TranslatedChapter, TranslatedChapter>>): Boolean {
            calls += "move started"
            moving.await()
            calls += "move ended"
            return true
        }

        override suspend fun delete(chapters: List<TranslatedChapter>): Boolean {
            calls += "delete"
            return true
        }

        // A page kept under the old key only, as an earlier build left it
        override suspend fun readPage(chapter: TranslatedChapter, to: String, index: Int, key: String) =
            if (key == "old") KeptPage.Bytes(byteArrayOf(1)) else KeptPage.None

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

    private val storage = TranslationStorage(MemoryTranslationCache(), files)

    // A delete in the middle of a carry would miss the files still on their way, which then land after it
    @Test
    fun `a delete waits for a carry under way, so it deletes what the carry brought`() = runTest {
        val move = MovedChapter(1, "/old", "/c", 1, "/s", "/c")
        launch { val _ = storage.carry(StoredType.MANGA, listOf(move)) }
        runCurrent()
        launch { val _ = storage.forget(listOf(chapter)) {} }
        runCurrent()

        moving.complete(Unit)
        runCurrent()

        calls shouldBe listOf("move started", "move ended", "delete")
    }

    // Whether a chapter keeps anything is read under the lock the write takes, so a write landing as the delete begins
    // still has its chapter's old lookup retired
    @Test
    fun `a delete retires the chapters a write meanwhile gave something to keep`() = runTest {
        val retired = mutableListOf<TranslatedChapter>()
        launch { storage.session().write(chapter, "en", mapOf("k" to "v"), Long.MAX_VALUE) }
        runCurrent()
        launch { val _ = storage.forget(listOf(chapter), { retired += it }) {} }
        runCurrent()

        writing.complete(Unit)
        runCurrent()

        retired shouldBe listOf(chapter)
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

            (page as KeptPage.Bytes).bytes.toList() shouldBe listOf<Byte>(1)
            (calls - "delete") shouldBe listOfNotNull(kept)
        }
}
