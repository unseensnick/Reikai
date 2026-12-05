package reikai.presentation.character

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.domain.character.CharacterSheet
import reikai.domain.character.CharacterText
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.character.SheetCharacter
import reikai.domain.entry.EntryId

/** Back pops an editor whose last write is still landing, while the listed sheet still shows the old text. */
class CharacterSheetModelTest {

    @BeforeEach
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `a character reopened while its editor is still writing opens that editor's draft`() = runTest {
        val leon = SheetCharacter(1, "Leon", "", "")
        val repository = FakeCharacterRepository(CharacterSheet(listOf(leon), emptyList()))
        val held = CompletableDeferred<Unit>()
        repository.beforeWrite = { held.await() }
        // In the background scope, so the held write is cancelled with the test whatever its outcome
        val model = CharacterSheetModel(EntryId.Novel(1L), repository, appScope = backgroundScope)
        val first = model.open(leon)
        first.edit(CharacterText("Leon", "The Lion", ""))
        first.flush()
        runCurrent()

        val reopened = model.open(leon)

        reopened.text.value shouldBe CharacterText("Leon", "The Lion", "")
    }
}
