package reikai.domain.character

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.character.CarriedCharacter.Added
import reikai.domain.character.CarriedCharacter.Existing

class CarrySheetTest {

    private fun text(name: String) = CharacterText(name, "", "")

    private fun sheet(vararg names: String, relations: List<PortableRelation> = emptyList()) =
        PortableSheet(names.map(::text), relations)

    @Test
    fun `a character the sheet has is kept and the rest are added`() {
        val carry = carrySheet(sheet("Léon", "Mira"), listOf(SheetCharacter(4, "leon", "kept", "")))

        carry.added shouldBe listOf(text("Mira"))
    }

    @Test
    fun `a relation is remapped onto the characters kept and added`() {
        val from = sheet("Leon", "Mira", relations = listOf(PortableRelation(1, 0, "sister")))

        val carry = carrySheet(from, listOf(SheetCharacter(4, "Leon", "", "")))

        carry.relations shouldBe listOf(CarriedRelation(Added(0), Existing(4), "sister"))
    }

    @Test
    fun `two characters sharing a name stay two and keep their own relations`() {
        val from = sheet("Leon", "Leon", "Mira", relations = listOf(PortableRelation(2, 1, "rival")))

        val carry = carrySheet(from, listOf(SheetCharacter(9, "Leon", "", "")))

        carry.added shouldBe listOf(text("Leon"), text("Mira"))
        carry.relations shouldBe listOf(CarriedRelation(Added(1), Added(0), "rival"))
    }

    @Test
    fun `a carry onto a sheet that already has it adds nothing`() {
        val into = listOf(SheetCharacter(1, "Leon", "", ""), SheetCharacter(2, "Mira", "", ""))
        val from = CharacterSheet(into, listOf(SheetRelation(1, 2, "brother"))).toPortable()

        val carry = carrySheet(from, into)

        carry.added shouldBe emptyList()
        carry.relations shouldBe listOf(CarriedRelation(Existing(1), Existing(2), "brother"))
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "a blank name, '  ', 0, 1",
        "an end out of range, Mira, 0, 5",
        "an end before the list, Mira, -1, 0",
        "its own character, Mira, 0, 0",
    )
    fun `a backup's bad row is skipped`(case: String, second: String, from: Int, to: Int) {
        val carry = carrySheet(sheet("Leon", second, relations = listOf(PortableRelation(from, to, "x"))), emptyList())

        carry.relations shouldBe emptyList()
    }

    @ParameterizedTest(name = "{0} and {1} are {2}")
    @CsvSource(
        "Léon, leon, alike",
        "'  Ánna  Marie ', anna marie, alike",
        "Ἀθηνᾶ, αθηνα, alike",
        "Ёжик, ежик, alike",
        "ＬＥＯＮ, leon, alike",
        "バルカ, ハルカ, apart",
        "ไก่, ไก, apart",
        "Leon!, Leon, apart",
    )
    fun `the name key folds accents only where they are not part of the letter`(a: String, b: String, how: String) {
        (characterNameKey(a) == characterNameKey(b)) shouldBe (how == "alike")
    }
}
