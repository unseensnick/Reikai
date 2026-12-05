package reikai.presentation.character

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.character.CharacterSheet
import reikai.domain.character.CharacterText
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.character.SheetCharacter
import reikai.domain.library.StoredType

/** An editor opening writes what was typed last, once, and never a character with no name. */
class CharacterEditSessionTest {

    private fun TestScope.session(repository: FakeCharacterRepository, opened: SheetCharacter? = null) =
        CharacterEditSession(StoredType.NOVELS, 1L, opened, repository, appScope = this)

    private fun named(name: String) = CharacterText(name, "", "")

    @Test
    fun `leaving the editor writes the last keystroke without waiting for the pause`() = runTest {
        val repository = FakeCharacterRepository()
        val session = session(repository)
        session.edit(named("Leon"))

        session.flush()
        runCurrent()

        repository.characters.map { it.name } shouldBe listOf("Leon")
        advanceUntilIdle()
    }

    @Test
    fun `a save still writing when the editor leaves is joined, not doubled`() = runTest {
        val repository = FakeCharacterRepository()
        val held = CompletableDeferred<Unit>()
        repository.beforeWrite = { held.await() }
        val session = session(repository)
        session.edit(named("Leo"))
        advanceTimeBy(CharacterEditSession.SAVE_DELAY_MILLIS + 1)

        session.edit(named("Leon"))
        session.flush()
        runCurrent()
        held.complete(Unit)
        advanceUntilIdle()

        repository.characters.map { it.name } shouldBe listOf("Leon")
    }

    @Test
    fun `an editor left with nothing typed writes nothing`() = runTest {
        val leon = SheetCharacter(1, "Leon", "", "")
        val repository = FakeCharacterRepository(CharacterSheet(listOf(leon), emptyList()))
        var writes = 0
        repository.beforeWrite = { writes++ }
        val session = session(repository, opened = leon)

        session.flush()
        advanceUntilIdle()

        writes shouldBe 0
    }

    @Test
    fun `a new character left without a name is never written`() = runTest {
        val repository = FakeCharacterRepository()
        val session = session(repository)
        session.edit(CharacterText(" ", "The Lion", ""))

        session.flush()
        advanceUntilIdle()

        repository.characters shouldBe emptyList()
    }

    @Test
    fun `a cleared name keeps the last one`() = runTest {
        val leon = SheetCharacter(1, "Leon", "", "")
        val repository = FakeCharacterRepository(CharacterSheet(listOf(leon), emptyList()))
        val session = session(repository, opened = leon)
        session.edit(CharacterText("", "The Lion", ""))

        session.flush()
        advanceUntilIdle()

        repository.characters.map { it.text } shouldBe listOf(CharacterText("Leon", "The Lion", ""))
    }
}
