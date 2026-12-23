package reikai.presentation.translate

import androidx.lifecycle.viewModelScope
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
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
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.character.CharacterRepository
import reikai.domain.character.CharacterText
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryName
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.GlossaryUses
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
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
            GlossaryTerm("레온이", "Leon", learned = true),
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

    private fun model(
        glossary: FakeGlossaryRepository,
        scope: TestScope,
        entry: EntryId = EntryId.Manga(1),
        preferences: TranslationPreferences = TranslationPreferences(EmittingPreferenceStore()),
        characters: CharacterRepository = FakeCharacterRepository(),
    ) = GlossaryModel(
        entry,
        glossary,
        mockk(relaxed = true),
        mockk(relaxed = true),
        preferences,
        mockk(relaxed = true),
        mockk(relaxed = true),
        characters,
        scope,
    ).also { models += it }

    private companion object {
        val leon = GlossaryName("Leon", listOf(GlossaryTerm("레온", "Leon"), GlossaryTerm("레온이", "Leon")))
        val reon = GlossaryName("Reon", listOf(GlossaryTerm("리온", "Reon")))
    }
}
