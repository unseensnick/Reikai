package reikai.translate

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.TranslationCacheRepository
import reikai.domain.translate.TranslationFilesStub
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import kotlin.time.Duration.Companion.seconds

/** Which of a details list's chapters show as translated whole. */
class FinishedChaptersTest {

    private class Files : TranslationFilesStub() {
        val held = mutableMapOf<String, Map<Long, String>>()
        override val finishedChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()
        override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = true
        var unreadable = false
        override suspend fun finished(chapters: List<TranslatedChapter>, to: String) =
            held[to].orEmpty().filterKeys { id -> chapters.any { it.chapterId == id } }.takeUnless { unreadable }
    }

    private object NoCache : TranslationCacheRepository {
        override suspend fun get(keys: Collection<String>) = emptyMap<String, String>()
        override suspend fun put(entries: Map<String, String>, chapter: CachedChapter?) = Unit
        override suspend fun forget(
            keys: Collection<String>,
            chapters: Collection<CachedChapter>,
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
            var shown: Map<Long, String>? = null
            val finished =
                FinishedChapters(TranslationStorage(NoCache, files, NoPendingCarries), preferences, FakeSpellings())
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                finished.of(flowOf(listOf(chapter))).collect { shown = it }
            }
            withClue("nothing finished") { shown shouldBe emptyMap() }

            files.held["en"] = mapOf(7L to "One")
            files.finishedChanges.tryEmit(Unit)
            withClue("a chapter finished") { shown shouldBe mapOf(7L to "One") }

            files.held["de"] = mapOf(7L to "Eins")
            preferences.targetLanguage().set("de")
            withClue("the reading language changed") { shown shouldBe mapOf(7L to "Eins") }

            preferences.enabled().set(false)
            withClue("translation switched off") { shown shouldBe emptyMap() }
        }

    @Test
    fun `a record that cannot be read keeps the marks shown until it can be read again`() = runTest {
        val seen = mutableListOf<Map<Long, String>>()
        val finished =
            FinishedChapters(TranslationStorage(NoCache, files, NoPendingCarries), preferences, FakeSpellings())
        files.held["en"] = mapOf(7L to "One")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            finished.of(flowOf(listOf(chapter))).collect { seen += it }
        }

        files.unreadable = true
        files.finishedChanges.tryEmit(Unit)
        advanceTimeBy(20.seconds)
        files.held["en"] = mapOf(7L to "Uno")
        files.unreadable = false
        advanceTimeBy(20.seconds)

        seen shouldBe listOf(mapOf(7L to "One"), mapOf(7L to "Uno"))
    }

    // A record that cannot be read is no record of nothing finished: the marks shown stay, and it is asked again later;
    // another language's marks are never shown for this one
    @Test
    fun `a record that cannot be read keeps the marks shown and is asked again, never another language's`() =
        runTest {
            val seen = mutableListOf<Map<Long, String>>()
            val finished =
                FinishedChapters(TranslationStorage(NoCache, files, NoPendingCarries), preferences, FakeSpellings())
            files.held["en"] = mapOf(7L to "One")
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                finished.of(flowOf(listOf(chapter))).collect { seen += it }
            }

            files.unreadable = true
            files.finishedChanges.tryEmit(Unit)
            files.held["de"] = mapOf(7L to "Eins")
            preferences.targetLanguage().set("de")
            files.unreadable = false
            advanceTimeBy(6.seconds)

            seen shouldBe listOf(mapOf(7L to "One"), emptyMap(), mapOf(7L to "Eins"))
        }

    @Test
    fun `a finished name shows the merged series' spelling`() = runTest {
        val own = GlossaryTerm("레온", "Leon", learned = true, language = "en")
        val spellings = FakeSpellings(
            listOf(EntryId.Novel(2) to listOf(own.copy(target = "Reon")), chapter.series to listOf(own)),
        )
        val finished =
            FinishedChapters(TranslationStorage(NoCache, files, NoPendingCarries), preferences, spellings)
        files.held["en"] = mapOf(7L to "Leon returns")
        val named = chapter.copy(chapterName = "레온의 귀환")

        finished.of(flowOf(listOf(named))).first { it.isNotEmpty() } shouldBe mapOf(7L to "Reon returns")
    }
}
