package reikai.domain.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType

/** A migrated or combined series keeps the glossary and translation settings the user gave the one it replaced. */
class CarryTranslationTest {

    private val glossary = FakeGlossaryRepository()
    private val settings = FakeNovelTranslationSettings()
    private val carry = GlossaryAndSettingsCarry(glossary, settings)

    @Test
    fun `a novel takes the other's glossary and settings, keeping its own and its epoch`() = runTest {
        glossary.put(StoredType.NOVELS, 1, GlossaryTerm("레온", "Leon"))
        glossary.put(StoredType.NOVELS, 2, GlossaryTerm("미라", "Mira"))
        settings.stored[1] = NovelTranslationSettings(promptId = "polish", learnNames = false, epoch = "old")
        settings.stored[2] = NovelTranslationSettings(learnNames = true)

        carry.await(EntryId.Novel(1), EntryId.Novel(2))

        glossary.terms(StoredType.NOVELS, 2).map { it.source }.sorted() shouldBe listOf("레온", "미라")
        settings.stored[2] shouldBe NovelTranslationSettings(promptId = "polish", learnNames = true, epoch = null)
    }
}
