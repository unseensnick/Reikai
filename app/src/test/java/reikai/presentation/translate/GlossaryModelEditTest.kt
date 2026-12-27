package reikai.presentation.translate

import androidx.lifecycle.viewModelScope
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.character.CharacterRepository
import reikai.domain.character.CharacterText
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryName
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.GlossaryUses
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.TranslationActions
import reikai.translate.TranslationPlanning
import reikai.translate.TranslationPlanning.PageReaderSetup
import reikai.translate.TranslationPlanning.SelectedEngine
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers

/** One action of the user's on the glossary is one write, announced once, never seen half done. */
class GlossaryModelEditTest {

    // Main, IO and Default on the test's own scheduler, so nothing the model starts outlives its test
    @BeforeEach
    fun main() {
        val _ = virtualDispatchers()
    }

    private val models = mutableListOf<GlossaryModel>()

    // Ended with its test, so nothing it started reports into the next one
    @AfterEach
    fun resetMain() {
        models.forEach { it.viewModelScope.cancel() }
        resetVirtualDispatchers()
    }

    /** What the user does to a glossary of Leon, matched by two spellings, and Reon, and the terms it leaves. */
    enum class Action(val act: (GlossaryModel) -> Unit, val left: List<GlossaryTerm>) {
        DELETE_A_NAME_OF_TWO_SPELLINGS({ it.delete(leon) }, reon.spellings),
        KEEP_A_NAME_OF_TWO_SPELLINGS_APART(
            { it.keepApart(leon) },
            reon.spellings + leon.spellings.map { it.copy(locked = true) },
        ),
        MERGE_A_NAME_OF_TWO_SPELLINGS(
            { it.merge(reon, listOf(leon)) },
            reon.spellings + leon.spellings.map { it.copy(target = "Reon") },
        ),
        IMPORT_TWO_NAMES(
            { it.import("Mira = 미라\nKai = 카이") },
            leon.spellings + reon.spellings + GlossaryTerm("미라", "Mira") + GlossaryTerm("카이", "Kai"),
        ),
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Action::class)
    fun `one glossary action is one write, announced once`(action: Action) = runTest {
        val glossary = FakeGlossaryRepository().apply {
            stored[StoredType.MANGA to 1L] = leon.spellings + reon.spellings
        }
        val model = model(glossary, this)
        advanceUntilIdle()
        val before = glossary.announced

        action.act(model)
        advanceUntilIdle()

        (glossary.announced - before) shouldBe 1
        glossary.terms(StoredType.MANGA, 1) shouldBe action.left
        model.terms.value shouldBe action.left
    }

    // The first edit's read of what it left takes longer than the second edit and its read
    @Test
    fun `two edits at once end showing what both left`() = runTest {
        val stored = FakeGlossaryRepository().apply {
            this.stored[StoredType.MANGA to 1L] = leon.spellings + reon.spellings
        }
        val delays = mutableListOf<Long>()
        val slow = object : GlossaryRepository by stored {
            override suspend fun terms(type: StoredType, entryId: Long) =
                stored.terms(type, entryId).also { delay(delays.removeFirstOrNull() ?: 0) }
        }
        val model = model(slow, this)
        advanceUntilIdle()
        delays += 100L

        model.delete(leon)
        model.delete(reon)
        advanceUntilIdle()

        model.terms.value shouldBe emptyList()
    }

    // ML Kit reads no prompt; a page reader the phone's detector leads only transcribes, so neither uses the series' own
    @ParameterizedTest(name = "{0}, text by {1}, backup {2}, pages read by {3}: shown {4}, Improve {5}")
    @CsvSource(
        "MANGA, ai, none, phone, true, true",
        "NOVELS, ai, none, phone, true, true",
        "MANGA, plain, none, whole, true, false",
        "NOVELS, plain, none, whole, false, false",
        "MANGA, plain, none, led, false, false",
        "MANGA, plain, none, phone, false, false",
        "NOVELS, plain, ai, phone, true, false",
        "MANGA, plain, plain, phone, false, false",
    )
    fun `a series' own prompt shows while any engine translating it reads one`(
        type: StoredType,
        text: String,
        backup: String,
        reader: String,
        shown: Boolean,
        improves: Boolean,
    ) = runTest {
        val global = TranslationPlanning.Global(
            isOn = true,
            translateNovels = true,
            engine = engine(text),
            backup = engine(backup),
            target = "en",
            prompts = TranslationPrompt.BUILT_IN,
            promptId = TranslationPrompt.TRANSLATE,
            chunkSize = 20,
            contextUnits = 3,
            sourceLanguage = "auto",
            manga = TranslationPlanning.MangaGlobal(
                reader = if (reader == "phone") {
                    PageReaderSetup.Phone
                } else {
                    PageReaderSetup.Engine(engine("ai")!!, leads = reader == "led", PageReaderSetup.Checks.OFF)
                },
            ),
        )
        val entry = if (type == StoredType.MANGA) EntryId.Manga(1) else EntryId.Novel(1)

        val model = model(FakeGlossaryRepository(), this, entry, planning = mockk { every { global() } returns global })
        advanceUntilIdle()

        model.own.value.let { (it != null) to (it?.improves == true) } shouldBe (shown to improves)
    }

    private fun engine(kind: String) = if (kind == "none") {
        null
    } else {
        SelectedEngine(mockk(relaxed = true) { every { takesPrompt } returns (kind == "ai") }, kind)
    }

    /** A dismissal is kept with those of every series, so one turned down here is still offered by another series. */
    @Test
    fun `an answered character goes on the sheet or is turned down for its series alone`() = runTest {
        val learned = listOf("미라" to "Mira", "레아" to "Rhea")
            .map { (source, target) -> GlossaryTerm(source, target, "character", learned = true) }
        val series = listOf(EntryId.Manga(1), EntryId.Manga(2), EntryId.Novel(1))
        val glossary = FakeGlossaryRepository().apply {
            series.forEach { stored[it.storedType to it.rawId] = learned }
        }
        val sheet = FakeCharacterRepository()
        val preferences = TranslationPreferences(EmittingPreferenceStore())
        val offers = series.associateWith { entry ->
            model(glossary, this, entry, preferences, sheet).characterOffers
                .also { offered -> backgroundScope.launch { offered.collect {} } }
        }
        advanceUntilIdle()
        val (mira, rhea) = checkNotNull(offers.getValue(series.first()).value)

        models.first().answerCharacterOffers(listOf(mira, rhea), add = listOf(mira))
        advanceUntilIdle()

        sheet.characters.map { it.text } shouldBe listOf(CharacterText("Mira", "미라", ""))
        // Mira is on the one sheet this fake keeps for them all
        offers.mapValues { (_, offered) -> offered.value } shouldBe
            mapOf(series[0] to emptyList(), series[1] to listOf(rhea), series[2] to listOf(rhea))
    }

    @Test
    fun `a deleted name comes back with each spelling's own kind, uses, lock and learned mark`() = runTest {
        val spellings = listOf(
            GlossaryTerm("레온", "Leon", "character", uses = GlossaryUses.KEEP),
            GlossaryTerm("레온이", "Leon", learned = true, language = "en"),
            GlossaryTerm("리온", "Leon", learned = true, locked = true),
        )
        val glossary = FakeGlossaryRepository().apply { stored[StoredType.MANGA to 1L] = spellings }
        val model = model(glossary, this)
        advanceUntilIdle()

        model.delete(GlossaryName("Leon", spellings))
        advanceUntilIdle()
        val left = glossary.terms(StoredType.MANGA, 1)
        model.undelete(GlossaryName("Leon", spellings))
        advanceUntilIdle()

        left shouldBe emptyList()
        glossary.terms(StoredType.MANGA, 1) shouldBe spellings
        model.terms.value shouldBe spellings
    }

    // One an engine learned in between gives way, as it does to any spelling of the user's
    @Test
    fun `an Undo leaves a spelling the user entered again since`() = runTest {
        val glossary = FakeGlossaryRepository().apply {
            stored[StoredType.MANGA to 1L] =
                listOf(GlossaryTerm("레온", "Lyon"), GlossaryTerm("레온이", "Lyon", learned = true))
        }
        val model = model(glossary, this)
        advanceUntilIdle()

        model.undelete(leon)
        advanceUntilIdle()

        glossary.terms(StoredType.MANGA, 1).associate { it.source to it.target } shouldBe
            mapOf("레온" to "Lyon", "레온이" to "Leon")
    }

    // The page says which language it lists, and one picked since is not what its names were read for
    @Test
    fun `a learned name is listed and deleted for the language the page was read in`() = runTest {
        val glossary = FakeGlossaryRepository().apply {
            stored[StoredType.MANGA to 1L] = listOf(learned("Leon", "en"), learned("León", "es"))
        }
        val preferences = readIn("en")
        val model = model(glossary, this, preferences = preferences)
        advanceUntilIdle()
        val listed = model.terms.value.orEmpty()

        preferences.targetLanguage().set("es")
        model.delete(GlossaryName("Leon", listed))
        advanceUntilIdle()

        listed shouldBe listOf(learned("Leon", "en"))
        glossary.terms(StoredType.MANGA, 1) shouldBe listOf(learned("León", "es"))
        model.terms.value shouldBe listOf(learned("León", "es"))
    }

    @Test
    fun `a learned name unlocked is learned for the language the page is read in`() = runTest {
        val locked = learned("Leon", "").copy(locked = true)
        val glossary = FakeGlossaryRepository().apply { stored[StoredType.MANGA to 1L] = listOf(locked) }
        val model = model(glossary, this)
        advanceUntilIdle()

        model.save(GlossaryName("Leon", listOf(locked)), NameDraft("Leon", "", null, listOf("레온"), emptySet()))
        advanceUntilIdle()

        glossary.terms(StoredType.MANGA, 1) shouldBe listOf(learned("Leon", "en"))
    }

    @Test
    fun `an imported name only another language learned is the user's, for every language`() = runTest {
        val glossary = FakeGlossaryRepository().apply {
            stored[StoredType.MANGA to 1L] = listOf(learned("Leon", "es"))
        }
        val model = model(glossary, this)
        advanceUntilIdle()

        model.import("Leon = 레온")
        advanceUntilIdle()

        glossary.terms(StoredType.MANGA, 1) shouldBe listOf(GlossaryTerm("레온", "Leon"))
    }

    @ParameterizedTest(name = "the database full {0}")
    @ValueSource(booleans = [true, false])
    fun `Retranslate this series says whether it could be done`(full: Boolean) = runTest {
        val actions = mockk<TranslationActions> {
            coEvery { retranslate(EntryId.Manga(1)) } answers { if (full) error("database or disk is full") }
        }

        model(FakeGlossaryRepository(), this, actions = actions).retranslate() shouldBe !full
    }

    private fun model(
        glossary: GlossaryRepository,
        scope: TestScope,
        entry: EntryId = EntryId.Manga(1),
        preferences: TranslationPreferences = readIn("en"),
        characters: CharacterRepository = FakeCharacterRepository(),
        planning: TranslationPlanning = mockk(relaxed = true),
        actions: TranslationActions = mockk(relaxed = true),
    ) = GlossaryModel(
        entry,
        glossary,
        mockk(relaxed = true),
        actions,
        preferences,
        planning,
        mockk(relaxed = true),
        characters,
        scope,
    ).also { models += it }

    private companion object {
        fun readIn(language: String) =
            TranslationPreferences(EmittingPreferenceStore()).apply { targetLanguage().set(language) }

        fun learned(target: String, language: String) =
            GlossaryTerm("레온", target, learned = true, language = language)

        val leon = GlossaryName("Leon", listOf(GlossaryTerm("레온", "Leon"), GlossaryTerm("레온이", "Leon")))
        val reon = GlossaryName("Reon", listOf(GlossaryTerm("리온", "Reon")))
    }
}
