package reikai.presentation.browse

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.domain.category.model.Category

/**
 * The add order both content types run. It is one implementation over each type's own verbs, so the
 * order is pinned here once rather than per type; what each type passes in is pinned at its own call
 * site. Background: docs/dev/subsystems/browse-and-sources.md.
 */
class AddSequenceTest {

    private val calls = mutableListOf<String>()

    private suspend fun favoriteSucceeding(): Long? {
        calls += "favorite"
        return 7L
    }

    private suspend fun favoriteFailing(): Long? {
        calls += "favorite"
        return null
    }

    private suspend fun file(id: Long, categoryIds: List<Long>) {
        calls += "file $id ${categoryIds.joinToString()}"
    }

    @Test
    fun `the favorite lands before the categories`() = runTest {
        val _ = addEntry({ listOf(3L) }, ::favoriteSucceeding, ::file)

        calls shouldBe listOf("favorite", "file 7 3")
    }

    @Test
    fun `a failed favorite files nothing`() = runTest {
        val _ = addEntry({ listOf(3L) }, ::favoriteFailing, ::file)

        calls shouldBe listOf("favorite")
    }

    @Test
    fun `a failed favorite reports the add abandoned`() = runTest {
        addEntry({ listOf(3L) }, ::favoriteFailing, ::file) shouldBe AddOutcome.Failed
    }

    @Test
    fun `no usable default writes nothing at all`() = runTest {
        val _ = addEntry({ null }, ::favoriteSucceeding, ::file)

        calls shouldBe emptyList()
    }

    @Test
    fun `no usable default asks the caller to prompt`() = runTest {
        addEntry({ null }, ::favoriteSucceeding, ::file) shouldBe AddOutcome.NeedsCategoryChoice
    }

    @Test
    fun `the picker's confirm writes both, favorite first`() = runTest {
        val _ = finishAdd(listOf(3L, 4L), ::favoriteSucceeding, ::file)

        calls shouldBe listOf("favorite", "file 7 3, 4")
    }

    @Test
    fun `an empty category choice still favorites`() = runTest {
        val _ = finishAdd(emptyList(), ::favoriteSucceeding, ::file)

        calls shouldBe listOf("favorite", "file 7 ")
    }

    @Test
    fun `an add with nowhere to file carries the prompt back with it`() = runTest {
        val selection = listOf(CheckboxState.State.None(category))

        addEntryOrPrompt({ null }, ::favoriteSucceeding, ::file) { selection } shouldBe
            AddFavoriteResult.NeedsCategoryChoice(selection)
    }

    @Test
    fun `an add that lands never builds a prompt nobody will see`() = runTest {
        addEntryOrPrompt({ listOf(3L) }, ::favoriteSucceeding, ::file) {
            calls += "picker"
            emptyList()
        } shouldBe AddFavoriteResult.Added

        calls shouldBe listOf("favorite", "file 7 3")
    }

    @Test
    fun `a failed favorite is reported as failed, not as something to choose`() = runTest {
        addEntryOrPrompt({ listOf(3L) }, ::favoriteFailing, ::file) { emptyList() } shouldBe
            AddFavoriteResult.Failed
    }
}

private val category = Category(id = 3L, name = "Reading", order = 0L, flags = 0L)
