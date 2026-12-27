package reikai.domain.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class CarryGlossaryTest {

    @Test
    fun `an entry the glossary lacks is added, a learned one too`() {
        val from = listOf(GlossaryTerm("레온", "Leon"), GlossaryTerm("미라", "Mira", learned = true, language = "es"))

        carryGlossary(from, into = emptyList(), "en") shouldBe from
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

        carryGlossary(from = listOf(term), into = listOf(there), "en") shouldBe listOf(term).filter { replaced }
    }

    @Test
    fun `a blank entry from a backup is skipped`() {
        carryGlossary(from = listOf(GlossaryTerm(" ", "X"), GlossaryTerm("가", "")), into = emptyList(), "en") shouldBe
            emptyList()
    }

    // One carried from before languages were kept is the one read in's, and one held from then applies to every one
    @ParameterizedTest(name = "held for {0}, carried for {1}: written for {2}")
    @CsvSource(
        "es, en, en",
        "es, es, ",
        "'', es, ",
        "es, '', en",
        "en, '', ",
    )
    fun `a learned entry is added where none is held for its language`(
        held: String,
        carried: String,
        written: String?,
    ) {
        val there = GlossaryTerm("레온", "Leon", learned = true, language = held)
        val term = GlossaryTerm("레온", "Reon", learned = true, language = carried)

        carryGlossary(from = listOf(term), into = listOf(there), "en") shouldBe
            listOfNotNull(written?.let { term.copy(language = it) })
    }

    @Test
    fun `an entry of the user's is carried in place of every learned one of its source`() {
        val learned = GlossaryTerm("레온", "Reon", learned = true, language = "es")
        val users = GlossaryTerm("레온", "Leon")

        carryGlossary(from = listOf(learned, users), into = listOf(learned.copy(language = "en")), "en") shouldBe
            listOf(users)
    }
}
