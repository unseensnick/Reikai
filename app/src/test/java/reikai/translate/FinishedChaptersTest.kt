package reikai.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.TranslationCacheRepository
import reikai.domain.translate.TranslationFilesStub
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore

/** Which of a details list's chapters show as translated whole. */
class FinishedChaptersTest {

    private class Files : TranslationFilesStub() {
        val held = mutableMapOf<String, Map<Long, String>>()
        override val finishedChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()
        override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = Unit
        override suspend fun finished(chapters: List<TranslatedChapter>, to: String) =
            held[to].orEmpty().filterKeys { id -> chapters.any { it.chapterId == id } }
    }

    private object NoCache : TranslationCacheRepository {
        override suspend fun get(keys: Collection<String>) = emptyMap<String, String>()
        override suspend fun get(keys: Collection<String>, chapter: CachedChapter) = get(keys)
        override suspend fun put(entries: Map<String, String>, chapter: CachedChapter?) = Unit
        override suspend fun forget(
            keys: Collection<String>,
            chapters: Collection<CachedChapter>,
            series: Collection<Pair<StoredType, Long>>,
        ) { }
        override suspend fun clear() = Unit
    }

    private val files = Files()
    private val preferences = TranslationPreferences(EmittingPreferenceStore()).apply {
        enabled().set(true)
        targetLanguage().set("en")
    }
    private val chapter = TranslatedChapter(EntryId.Novel(1), 7, "src", "Novel", "Chapter", "/c")

    @Test
    fun `a list's marks follow chapters finishing and the reading language, and go while translation is off`() =
        runTest {
            val seen = mutableListOf<Map<Long, String>>()
            val finished = FinishedChapters(TranslationStorage(NoCache, files), preferences)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                finished.of(flowOf(listOf(chapter))).collect { seen += it }
            }

            files.held["en"] = mapOf(7L to "One")
            files.finishedChanges.tryEmit(Unit)
            files.held["de"] = mapOf(7L to "Eins")
            preferences.targetLanguage().set("de")
            preferences.enabled().set(false)

            seen shouldBe listOf(emptyMap(), mapOf(7L to "One"), mapOf(7L to "Eins"), emptyMap())
        }
}
