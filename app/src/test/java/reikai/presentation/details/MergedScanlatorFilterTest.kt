package reikai.presentation.details

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * A merged manga's scanlator filter over the sources on screen (DetailsChipViewConformanceTest pins
 * which those are): what it lists, and that saving applies only what changed.
 */
class MergedScanlatorFilterTest {

    @Test
    fun `hiding unnamed groups across the merge preserves separate chip choices`() {
        val targets = listOf(1L, 2L)
        val groups = mapOf(1L to setOf("", "Unknown"), 2L to setOf(""))
        val hidden = mapOf(1L to setOf("Unknown"), 2L to setOf(""))
        val view = scanlatorFilterView(targets, groups, hidden)
        view shouldBe ScanlatorFilterView(setOf("", "Unknown"), setOf("Unknown"))
        scanlatorWrites(targets, hidden, view.excluded, view.excluded + "") shouldBe
            mapOf(1L to setOf("", "Unknown"))
    }

    private val available = mapOf(1L to setOf("Alpha", "Beta"), 2L to setOf("Beta", "Gamma"))
    private val excluded = mapOf(1L to setOf("Alpha"), 2L to setOf("Gamma"))

    @Test
    fun `a scanlator only a sibling has is listed under All`() {
        scanlatorFilterView(listOf(1L, 2L), available, excluded).available shouldBe setOf("Alpha", "Beta", "Gamma")
    }

    @Test
    fun `a scanlator hidden on every source that has it shows as hidden under All`() {
        scanlatorFilterView(listOf(1L, 2L), available, excluded).excluded shouldBe setOf("Alpha", "Gamma")
    }

    @Test
    fun `a scanlator another source still shows is not shown as hidden under All`() {
        val both = mapOf(1L to setOf("Beta"), 2L to setOf("Beta"))
        val hiddenOnOne = mapOf(1L to setOf("Beta"), 2L to emptySet<String>())
        scanlatorFilterView(listOf(1L, 2L), both, hiddenOnOne).excluded shouldBe emptySet()
    }

    @Test
    fun `a hidden scanlator no source has any more is not listed as hidden`() {
        scanlatorFilterView(listOf(1L), mapOf(1L to setOf("Beta")), mapOf(1L to setOf("Gone"))).excluded shouldBe
            emptySet()
    }

    @Test
    fun `a chip lists only its own source's scanlators`() {
        scanlatorFilterView(listOf(2L), available, excluded) shouldBe
            ScanlatorFilterView(available = setOf("Beta", "Gamma"), excluded = setOf("Gamma"))
    }

    @Test
    fun `hiding a scanlator under All hides it on every source`() {
        val shown = setOf("Alpha", "Gamma")
        scanlatorWrites(listOf(1L, 2L), excluded, shown, chosen = shown + "Beta") shouldBe
            mapOf(1L to setOf("Alpha", "Beta"), 2L to setOf("Gamma", "Beta"))
    }

    @Test
    fun `showing a scanlator under All shows it on every source that hid it`() {
        val both = mapOf(1L to setOf("Beta"), 2L to setOf("Beta"))
        scanlatorWrites(listOf(1L, 2L), both, shown = setOf("Beta"), chosen = emptySet()) shouldBe
            mapOf(1L to emptySet(), 2L to emptySet())
    }

    @Test
    fun `a source whose hidden set does not change is not written`() {
        val shown = setOf("Alpha")
        val own = mapOf(1L to setOf("Alpha"), 2L to emptySet())
        // Untick nothing, tick nothing: neither source changes.
        scanlatorWrites(listOf(1L, 2L), own, shown, chosen = shown) shouldBe emptyMap()
    }
}
