package reikai.presentation.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.glossaryNames
import reikai.presentation.recents.EmittingPreferenceStore

class SpellAsModelTest {

    private val preferences = TranslationPreferences(EmittingPreferenceStore()).apply { targetLanguage().set("en") }

    @Test
    fun `the names offered are those of the language read in`() = runTest {
        val glossary = FakeGlossaryRepository().apply {
            stored[StoredType.NOVELS to 1L] = listOf(
                GlossaryTerm("미라", "Mira"),
                GlossaryTerm("레온", "Leon", learned = true, language = "en"),
                GlossaryTerm("레온", "León", learned = true, language = "es"),
            )
        }
        val model = SpellAsModel(glossary, preferences, this)

        model.load(EntryId.Novel(1))

        model.names.value?.map { it.target } shouldBe listOf("Leon", "Mira")
    }

    // The entry it is saved over decides its learned mark, and another language's was never shown
    @Test
    fun `a spelling another language learned is saved as the user's, for every language`() = runTest {
        val glossary = FakeGlossaryRepository().apply {
            stored[StoredType.NOVELS to 1L] =
                listOf(GlossaryTerm("Reon", "Leon", learned = true, language = "es"))
        }

        SpellAsModel(glossary, preferences, this).save(EntryId.Novel(1), "Reon", null, "Leon")
        testScheduler.advanceUntilIdle()

        glossary.terms(StoredType.NOVELS, 1) shouldBe listOf(GlossaryTerm("Reon", "Leon"))
    }

    @Test
    fun `a selected spelling joins the picked name with its kind and uses, as the user's own`() = runTest {
        val glossary = FakeGlossaryRepository().apply {
            put(StoredType.NOVELS, 1, GlossaryTerm("레온", "Leon", "character", uses = 3))
            put(StoredType.NOVELS, 1, GlossaryTerm("Reon", "Reon", learned = true))
        }
        val model = SpellAsModel(glossary, preferences, this)
        val leon = glossaryNames(glossary.terms(StoredType.NOVELS, 1)).single { it.target == "Leon" }

        model.save(EntryId.Novel(1), "Reon", leon, "Leon")
        testScheduler.advanceUntilIdle()

        glossary.terms(StoredType.NOVELS, 1).single { it.source == "Reon" } shouldBe
            GlossaryTerm("Reon", "Leon", "character", uses = 3)
    }

    @Test
    fun `a learned spelling picked for its own name is kept as the user's`() = runTest {
        val glossary = FakeGlossaryRepository().apply {
            put(StoredType.NOVELS, 1, GlossaryTerm("Reon", "Leon", learned = true))
        }
        val leon = glossaryNames(glossary.terms(StoredType.NOVELS, 1)).single()

        SpellAsModel(glossary, preferences, this).save(EntryId.Novel(1), "Reon", leon, "Leon")
        testScheduler.advanceUntilIdle()

        glossary.terms(StoredType.NOVELS, 1).single().isUsers shouldBe true
    }
}
