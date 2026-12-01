package reikai.presentation.novel.browse

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.novel.source.NovelFilterSuggestions

/** The lookup over a fake plugin whose answers take [callMs] and fail for the queries in [failing]. */
class FilterSuggestionLookupTest {

    private val asked = mutableListOf<String>()
    private val finished = mutableListOf<String>()
    private var callMs = 100L
    private val failing = mutableSetOf<String>()

    private fun TestScope.lookup() = FilterSuggestionLookup(
        this,
        NovelFilterSuggestions { key, query ->
            asked += "$key:$query"
            delay(callMs)
            if (query in failing) error("site down")
            finished += "$key:$query"
            listOf("$query one", "$query two")
        },
    )

    @Test
    fun `only the query typed last is asked, a pause after the last keystroke`() = runTest {
        val lookup = lookup()
        lookup.ask("tags", "har")
        advanceTimeBy(200)
        lookup.ask("tags", "harr")
        advanceTimeBy(249)
        runCurrent()

        asked shouldBe emptyList()
        advanceUntilIdle()
        asked shouldBe listOf("tags:harr")
        lookup.shown.value shouldBe FilterSuggestions("tags", listOf("harr one", "harr two"))
    }

    @Test
    fun `a query shorter than three characters asks nothing and hides the list`() = runTest {
        val lookup = lookup()
        lookup.ask("tags", "harry")
        advanceUntilIdle()

        lookup.ask("tags", " ha ")
        advanceUntilIdle()

        asked shouldBe listOf("tags:harry")
        lookup.shown.value shouldBe null
    }

    @Test
    fun `surrounding spaces are not part of the query`() = runTest {
        val lookup = lookup()
        lookup.ask("tags", "harry ")
        advanceUntilIdle()

        asked shouldBe listOf("tags:harry")
    }

    @Test
    fun `a query asked before shows again without asking the plugin`() = runTest {
        val lookup = lookup()
        lookup.ask("tags", "harry")
        advanceUntilIdle()
        lookup.ask("tags", "draco")
        advanceUntilIdle()

        lookup.ask("tags", "harry")
        advanceUntilIdle()

        asked shouldBe listOf("tags:harry", "tags:draco")
        lookup.shown.value shouldBe FilterSuggestions("tags", listOf("harry one", "harry two"))
    }

    @Test
    fun `queries typed during a call wait for it, which runs to the end, and only the latest is asked`() = runTest {
        callMs = 1_000
        val lookup = lookup()
        lookup.ask("tags", "harry")
        advanceTimeBy(300)
        lookup.ask("tags", "herm")
        advanceTimeBy(300)
        lookup.ask("tags", "hermione")
        advanceUntilIdle()

        asked shouldBe listOf("tags:harry", "tags:hermione")
        finished shouldBe listOf("tags:harry", "tags:hermione")
    }

    @Test
    fun `an answer to a query no longer typed is not shown`() = runTest {
        callMs = 1_000
        val lookup = lookup()
        lookup.ask("tags", "harry")
        advanceTimeBy(300)
        lookup.ask("tags", "ha")
        advanceUntilIdle()

        lookup.shown.value shouldBe null
    }

    @Test
    fun `a query that failed is asked again when typed again`() = runTest {
        failing += "harry"
        val lookup = lookup()
        lookup.ask("tags", "harry")
        advanceUntilIdle()
        failing.clear()

        lookup.ask("tags", "harry")
        advanceUntilIdle()

        asked shouldBe listOf("tags:harry", "tags:harry")
        lookup.shown.value shouldBe FilterSuggestions("tags", listOf("harry one", "harry two"))
    }

    @Test
    fun `a failing filter pauses longer before its next query, and another filter does not`() = runTest {
        failing += "harry"
        val lookup = lookup()
        lookup.ask("tags", "harry")
        advanceUntilIdle()

        lookup.ask("tags", "draco")
        advanceTimeBy(499)
        runCurrent()
        asked shouldBe listOf("tags:harry")
        advanceTimeBy(1)
        runCurrent()
        asked shouldBe listOf("tags:harry", "tags:draco")

        advanceUntilIdle()
        lookup.ask("fandoms", "potter")
        advanceTimeBy(250)
        runCurrent()
        asked shouldBe listOf("tags:harry", "tags:draco", "fandoms:potter")
    }
}
