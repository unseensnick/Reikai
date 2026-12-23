package reikai.domain.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class CarryGlossaryTest {

    @Test
    fun `an entry the glossary lacks is added, a learned one too`() {
        val from = listOf(GlossaryTerm("레온", "Leon"), GlossaryTerm("미라", "Mira", learned = true))

        carryGlossary(from, into = emptyList()) shouldBe from
    }

    // Only a learned entry nobody locked gives way, and only to one the user wrote or locked
    @ParameterizedTest(name = "held {0} (locked {1}), carried {2} (locked {3}): replaced {4}")
    @CsvSource(
        "user, false, user, false, false",
        "user, false, learned, true, false",
        "learned, true, user, false, false",
        "learned, false, learned, false, false",
        "learned, false, user, false, true",
        "learned, false, learned, true, true",
    )
    fun `a held entry gives way only when it is learned and unlocked and the carried one is the user's`(
        held: String,
        heldLocked: Boolean,
        carried: String,
        carriedLocked: Boolean,
        replaced: Boolean,
    ) {
        val there = GlossaryTerm("레온", "Leon", learned = held == "learned", locked = heldLocked)
        val term = GlossaryTerm("레온", "Reon", learned = carried == "learned", locked = carriedLocked)

        carryGlossary(from = listOf(term), into = listOf(there)) shouldBe listOf(term).filter { replaced }
    }

    @Test
    fun `a blank entry from a backup is skipped`() {
        carryGlossary(from = listOf(GlossaryTerm(" ", "X"), GlossaryTerm("가", "")), into = emptyList()) shouldBe
            emptyList()
    }
}
