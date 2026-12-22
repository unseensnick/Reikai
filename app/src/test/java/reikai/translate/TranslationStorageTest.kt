package reikai.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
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

    private val files = object : TranslationFilesStub() {
        override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()

        override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = Unit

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
}
