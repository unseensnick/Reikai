package reikai.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.NameSpellings
import reikai.domain.translate.groupSpellings

/** Where in a translation a name of a merged series is respelled, by the original beside it. */
class RespelledTextTest {

    private fun learned(source: String, target: String) = GlossaryTerm(source, target, learned = true)

    private fun spellings(
        first: List<GlossaryTerm>,
        second: List<GlossaryTerm>,
    ): NameSpellings = groupSpellings(listOf(1 to first, 2 to second)).getValue(2)

    private val series = spellings(
        listOf(
            learned("레온", "Leon"),
            learned("이리", "Iri"),
            learned("마왕", "the Demon King"),
            learned("도온", "Dawn"),
            learned("화평", "和萍"),
        ),
        listOf(
            learned("레온", "Reon"),
            learned("이리", "I"),
            learned("마왕", "Demon Lord"),
            learned("도온", "Don"),
            learned("화평", "和平"),
            learned("하트", "Reon Hart"),
            learned("상회", "Tom & Reon"),
        ),
    )

    @ParameterizedTest(name = "{1} as {2}")
    @CsvSource(
        delimiter = '|',
        value = [
            "레온이 왔다 | Reon came. | Leon came.",
            "레<b1>온</b1>이 왔다 | Reon came. | Leon came.",
            "그가 왔다 | Reon came. | Reon came.",
            "가지 마! | Don't go! | Don't go!",
            "도온, 가지 마! | Don't go, Don! | Don't go, Dawn!",
            "도온, 가지 마! | Don’t go, Don! | Don’t go, Dawn!",
            "도온의 검 | Don's sword | Dawn's sword",
            "도온의 검 | He said 'Don' | He said 'Dawn'",
            "레온! | R-Reon! Reon! | R-Reon! Leon!",
            "레온! | Re-Reon! | Re-Reon!",
            "레온! | ex-Reon | ex-Leon",
            "레온! | Re<b1>on</b1> | Re<b1>on</b1>",
            "마왕 | The Demon Lord and my Demon Lord | The Demon King and my Demon King",
            "이리, 나야 | I, I am here | I, I am here",
            "레온! | Reonard and Reon | Reonard and Leon",
            "레온 하트 | Reon Hart, or Reon | Reon Hart, or Leon",
            "레온 하트 | <b1>Reon</b1> Hart, or <i2>Reon</i2> | <b1>Reon</b1> Hart, or <i2>Leon</i2>",
            "레온 상회 | Tom & Reon, says Reon | Tom & Reon, says Leon",
        ],
    )
    fun `a name is respelled where its original holds it`(original: String, answer: String, shown: String) {
        series.respell(answer, original, "en") shouldBe shown
    }

    @ParameterizedTest(name = "code {0}")
    @CsvSource("10", "160")
    fun `a longer name is met across a line break or a hard space`(space: Int) {
        val answer = "Reon${space.toChar()}Hart"

        series.respell(answer, "레온 하트", "en") shouldBe answer
    }

    // A name there is met inside other words, its original holding both
    @Test
    fun `a script without spaces keeps the spelling it was answered in`() {
        series.respell("世界，和平！", "화평이 바라는 세계 평화", "zh-CN") shouldBe "世界，和平！"
    }
}
