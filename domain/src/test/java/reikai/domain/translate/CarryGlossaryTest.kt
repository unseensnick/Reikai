package reikai.domain.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class CarryGlossaryTest {

    @Test
    fun `an entry the glossary lacks is added and one it has is kept`() {
        carryGlossary(
            from = listOf(GlossaryTerm("레온", "Reon"), GlossaryTerm("미라", "Mira")),
            into = listOf(GlossaryTerm("레온", "Leon")),
        ) shouldBe listOf(GlossaryTerm("미라", "Mira"))
    }

    @Test
    fun `the user's own entry replaces a learned one nobody touched`() {
        carryGlossary(
            from = listOf(GlossaryTerm("레온", "Leon")),
            into = listOf(GlossaryTerm("레온", "Reon", learned = true)),
        ) shouldBe listOf(GlossaryTerm("레온", "Leon"))
    }

    @Test
    fun `a learned entry never replaces one the user locked`() {
        carryGlossary(
            from = listOf(GlossaryTerm("레온", "Reon", learned = true)),
            into = listOf(GlossaryTerm("레온", "Leon", learned = true, locked = true)),
        ) shouldBe emptyList()
    }

    @Test
    fun `a blank entry from a backup is skipped`() {
        carryGlossary(from = listOf(GlossaryTerm(" ", "X"), GlossaryTerm("가", "")), into = emptyList()) shouldBe
            emptyList()
    }
}
