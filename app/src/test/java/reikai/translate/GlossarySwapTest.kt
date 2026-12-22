package reikai.translate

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
        swap("레온 왔다", "레온" to "Leon", spaced = false).restore("LEON came, and leon left", spacedTarget = true) shouldBe
            "Leon came, and leon left"
    }

    @Test
    fun `a spelling not swapped into the unit is never rewritten`() {
        swap("왔다", "레온" to "Leon").restore("leon came", spacedTarget = true) shouldBe "leon came"
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        // A longer word holding the spelling's letters is left alone, case changed or not
        "the leopard leo., the leopard Leo.",
        "Leonard met leo., Leonard met Leo.",
    )
    fun `a spelling is put back only at word edges in a spaced target`(answer: String, restored: String) {
        swap("레오 왔다", "레오" to "Leo", spaced = false).restore(answer, spacedTarget = true) shouldBe restored
    }

    @Test
    fun `a spelling is put back against the next character in an unspaced target`() {
        swap("레온 왔다", "레온" to "Leon", spaced = false).restore("LEON来了", spacedTarget = false) shouldBe "Leon来了"
    }

    @ParameterizedTest(name = "uses {0}, learned {1}: respelled {2}")
    @CsvSource(", false, true", "4, false, true", "1, false, false", ", true, false")
    fun `text already in the reading language takes the user's names that apply to it, at word edges`(
        uses: Int?,
        learned: Boolean,
        respelled: Boolean,
    ) {
        val term = GlossaryTerm("Reon", "Leon", learned = learned, uses = uses)

        GlossarySwap.respell("Reon met Reonard.", listOf(term), spaced = true) shouldBe
            if (respelled) "Leon met Reonard." else "Reon met Reonard."
    }

    @Test
    fun `a chapter's names are respelled in its text alone, its markup and spacing left as they were`() {
        val html = "<p><ruby>漢<rt>kan</rt></ruby> Reon <b>met</b>  Reonard.<sup>1</sup></p>"

        GlossarySwap.respellHtml(html, listOf(GlossaryTerm("Reon", "Leon")), spaced = true) shouldBe
            "<p><ruby>漢<rt>kan</rt></ruby> Leon <b>met</b>  Reonard.<sup>1</sup></p>"
    }

    // A unit's key holds a user term only where the swap changes the unit, encoded as keys always were
    @ParameterizedTest(name = "{0} in {1}, spaced {2}: keyed {3}")
    @CsvSource(
        delimiter = '|',
        value = [
            "레온 | 레온 왔다 | true | 레온\u0002Leon",
            "레온 | 카레온다 | true | ''",
            "가 | 가 왔다 | true | ''",
            "레온 | 다 왔다 | true | ''",
            "レオン | レオンは来た | false | レオン\u0002Leon",
        ],
    )
    fun `a user term keys a unit only where it is swapped there`(
        source: String,
        unit: String,
        spaced: Boolean,
        keyed: String,
    ) {
        val terms = listOf(GlossaryTerm(source, "Leon"))

        GlossarySwap.of(unit, terms, spaced).keyPart shouldBe keyed
    }

    // The swap takes the longest term first in one pass, so one met only inside a longer term, or inside a tag, is
    // never swapped there, and an edit to it must re-ask nothing
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "Kim Dokja smiled. | Kim=Gim, Kim Dokja=Kim Dokja | true",
            "Kim smiled at Kim Dokja. | Kim=Gim, Kim Dokja=Kim Dokja | true",
            "Kim Dokja Park | Kim Dokja=KD, Dokja Park=DP | true",
            "레온하트와 레온 | 레온=Leon, 레온하트=Leonhart | false",
            "레온하트 | 레온=Leon, 레온하트=Leonhart | false",
            "<b1>Leon</b1> came | b1=X, Leon=Leon | true",
        ],
    )
    fun `a unit's key names exactly the terms an edit to would change what is sent`(
        unit: String,
        pairs: String,
        spaced: Boolean,
    ) {
        val terms = pairs.split(", ").map { it.split("=").let { (source, target) -> GlossaryTerm(source, target) } }
        val sent = GlossarySwap.of(unit, terms, spaced).text
        val changesSent = terms.filter { term ->
            val edited = terms.map { if (it == term) it.copy(target = "\u0003") else it }
            GlossarySwap.of(unit, edited, spaced).text != sent
        }

        GlossarySwap.of(unit, terms, spaced).keyPart shouldBe GlossarySwap.encoded(changesSent)
    }
}
