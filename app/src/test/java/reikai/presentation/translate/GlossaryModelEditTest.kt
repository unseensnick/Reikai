package reikai.presentation.translate

import androidx.lifecycle.viewModelScope
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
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
import reikai.domain.entry.EntryId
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

    private var model: GlossaryModel? = null

    // Ended with its test, so nothing it started reports into the next one
    @AfterEach
    fun resetMain() {
        model?.viewModelScope?.cancel()
        resetVirtualDispatchers()
    }

    private val name = GlossaryName("Leon", listOf(GlossaryTerm("레온", "Leon"), GlossaryTerm("레온이", "Leon")))

    enum class Action(val act: (GlossaryModel, GlossaryName) -> Unit) {
        DELETE_A_NAME_OF_TWO_SPELLINGS({ model, name -> model.delete(name) }),
        KEEP_A_NAME_OF_TWO_SPELLINGS_APART({ model, name -> model.keepApart(name) }),
        MERGE_TWO_SPELLINGS({ model, name -> model.merge(name, listOf(GlossaryName("Reon", name.spellings))) }),
        IMPORT_TWO_NAMES({ model, _ -> model.import("Mira = 미라\nKai = 카이") }),
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Action::class)
    fun `one glossary action is one write, announced once`(action: Action) = runTest {
        val glossary = FakeGlossaryRepository().apply {
            stored[StoredType.MANGA to 1L] = name.spellings
        }
        val model = model(glossary, this)
        advanceUntilIdle()
        val before = glossary.announced

        action.act(model, name)
        advanceUntilIdle()

        (glossary.announced - before) shouldBe 1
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

        model.undelete(name)
        advanceUntilIdle()

        glossary.terms(StoredType.MANGA, 1).associate { it.source to it.target } shouldBe
            mapOf("레온" to "Lyon", "레온이" to "Leon")
    }

    private fun model(glossary: FakeGlossaryRepository, scope: TestScope) = GlossaryModel(
        EntryId.Manga(1),
        glossary,
        mockk(relaxed = true),
        mockk(relaxed = true),
        TranslationPreferences(EmittingPreferenceStore()),
        mockk(relaxed = true),
        mockk(relaxed = true),
        mockk(relaxed = true),
        scope,
    ).also { model = it }
}
