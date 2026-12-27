@file:OptIn(EngineTransport::class)

package reikai.translate

import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.TranslationFilesStub
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.domain.translate.readInto
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.LearnedName
import reikai.translate.engine.Readiness
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult

/** A series read in one language, then another, then the first again, by the real planning and translator. */
class LearnedNameLanguageTest {

    private val spelled = mapOf("es" to "León", "en" to "Leon")

    private val engine = object : TranslationEngine {
        override val id = 9L
        override val name = "Fake"
        override val requiresApiKey = false
        override val isOffline = true
        override val tags = TagHandling.AS_WRITTEN
        override val cacheKey = "fake"
        override val takesPrompt = true
        val listed = mutableListOf<List<String>>()

        override suspend fun readiness(from: String, to: String) = Readiness.READY

        override suspend fun translate(request: TranslationRequest): TranslationResult {
            listed += request.terms.map { it.second }
            val name = spelled.getValue(request.to)
            return TranslationResult.Success(
                request.texts.map { "$name ${request.to} ${it.length}" },
                names = listOf(LearnedName("레온", name, "character")),
            )
        }
    }
    private val preferences = TranslationPreferences(EmittingPreferenceStore()).apply { enabled().set(true) }
    private val glossary = FakeGlossaryRepository()
    private val spellings = FakeSpellings(glossary)
    private val planning = TranslationPlanning(
        preferences,
        object : EngineSelection {
            override fun selected() = engine
        },
        glossary,
        mockk(relaxed = true),
        spellings,
    )
    private val storage = TranslationStorage(
        MemoryTranslationCache(),
        object : TranslationFilesStub() {
            override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()

            override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = true
        },
        NoPendingCarries,
    )

    // One chapter's text read in the language picked, and the names listed for it then
    private suspend fun TestScope.read(type: StoredType, to: String, text: String): List<String> {
        preferences.targetLanguage().set(to)
        val global = planning.global()
        val spec = planning.spec(
            global,
            global.readsAs,
            TranslatedChapter(EntryId.of(type, 1), 10, "src", "Series", "Chapter 1", "/c1"),
            listOf(text),
            "ko",
            planning.target(),
            null,
            global.prompts.first { it.id == TranslationPrompt.TRANSLATE },
            false,
            SeriesEpochs("1"),
        )
        val _ = ChapterTranslator(this, storage, spellings, EchoedAnswers { null }, PaidRequests())
            .translate(spec, TranslationCaller(Consent.FREE) { true })
        return glossary.terms(type, 1).readInto(to).map { it.target }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a name learned in one language is neither listed nor shown in another, and is back with it, asking nothing`(
        type: StoredType,
    ) = runTest {
        val spanish = read(type, "es", "레온 왔다")
        val english = read(type, "en", "레온 왔다")
        val asked = engine.listed.toList()
        val again = read(type, "es", "레온 왔다")
        val askedAgain = engine.listed.size
        val _ = read(type, "es", "그리고 레온 갔다")

        asked shouldBe listOf(emptyList(), emptyList())
        listOf(spanish, english, again) shouldBe listOf(listOf("León"), listOf("Leon"), listOf("León"))
        askedAgain shouldBe asked.size
        engine.listed.last() shouldBe listOf("León")
    }
}
