package reikai.novel.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.translate.GlossaryTerm

class GlossarySwapTest {

    private fun swap(unit: String, vararg terms: Pair<String, String>, spaced: Boolean = true) =
        GlossarySwap.of(unit, terms.map { GlossaryTerm(it.first, it.second) }, spaced)

    @Test
    fun `the longest term is swapped first`() {
        swap("레온하트와 레온", "레온" to "Leon", "레온하트" to "Leonhart", spaced = false).text shouldBe "Leonhart와 Leon"
    }

    @Test
    fun `a term is swapped only at word edges in a spaced script`() {
        swap("Leonard met Leo.", "Leo" to "Reo").text shouldBe "Leonard met Reo."
    }

    @ParameterizedTest(name = "learned {0}, locked {1}: swapped {2}")
    @CsvSource("false, false, true", "true, false, false", "true, true, true")
    fun `only the user's own terms are swapped into the text`(learned: Boolean, locked: Boolean, swapped: Boolean) {
        val term = GlossaryTerm("레온", "Leon", learned = learned, locked = locked)

        GlossarySwap.of("레온 왔다", listOf(term), spacedSource = true).text shouldBe
            if (swapped) "Leon 왔다" else "레온 왔다"
    }

    @Test
    fun `a term of one character is never swapped`() {
        swap("검을 든 검", "검" to "Sword").text shouldBe "검을 든 검"
    }

    @Test
    fun `a term never reaches into a tag`() {
        swap("<b1>b1 왔다</b1>", "b1" to "Bee").text shouldBe "<b1>Bee 왔다</b1>"
    }

    @Test
    fun `a spelling the engine changed the case of is put back, no more times than it was swapped`() {
        swap("레온 왔다", "레온" to "Leon", spaced = false).restore("LEON came, and leon left") shouldBe
            "Leon came, and leon left"
    }

    @Test
    fun `a spelling not swapped into the unit is never rewritten`() {
        swap("왔다", "레온" to "Leon").restore("leon came") shouldBe "leon came"
    }
}
