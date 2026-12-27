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
            learned("도온", "Dawn"),
        ),
        listOf(
            learned("레온", "Reon"),
            learned("이리", "I"),
            learned("도온", "Don"),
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

    // Two members as `term=Spelling` entries, the first one's preferred
    private fun shown(names: String, original: String, answer: String, to: String, isPage: Boolean = false): String {
        val (first, second) = names.split("/").map { member ->
            member.split(",").map { it.trim().split("=") }.map { (source, target) -> learned(source, target) }
        }
        return spellings(first, second).respell(answer, original, to, isPage)
    }

    @ParameterizedTest(name = "{0}: {3}")
    @CsvSource(
        delimiter = '|',
        value = [
            "a surname more | 독자=Kim Dokja / 독자=Dok-ja | 독자! | Kim Dok-ja | Kim Dok-ja",
            "a title more | 레나=Lady Elena / 레나=Elaina | 레나 | Lady Elaina | Lady Elaina",
            "an honorific more, met after a title | 다나카=Tanaka-san / 다나카=Tanaka | 다나카 | Mr. Tanaka | Mr. Tanaka",
            "an honorific more, met before another | 다나카=Tanaka-san / 다나카=Tanaka | 다나카 | Tanaka-sensei | Tanaka-sensei",
            "a hyphen alone | 독자=Dokja / 독자=Dok-ja | 독자! | Dok-ja! | Dokja!",
            "an article less | 폐하=Emperor / 폐하=His Majesty | 폐하 | His Majesty rose. | His Majesty rose.",
            "after a | 선배=Elder / 선배=Senior | 선배 | He is a Senior. | He is a Senior.",
            "after an | 선배=Senior / 선배=Elder | 선배 | An Elder came. | An Elder came.",
            "after no article | 선배=Elder / 선배=Senior | 선배 | Tell Senior. | Tell Elder.",
            "all in capitals | 레온=Leon / 레온=Reon | 레온! | REON! | LEON!",
            "a possessive in capitals | 레온=Leon / 레온=Reon | 레온의 검 | REON’S SWORD | LEON’S SWORD",
            "a contraction in capitals | 도온=Dawn / 도온=Don | 도온, 가지 마 | DON'T GO, DON | DON'T GO, DAWN",
            "one letter with a full stop | 제이=K. / 제이=j. | 제이 | J. Smith and j. Smith | J. Smith and K. Smith",
            "a word beside the name | 윌리=Wil / 윌리=Will | 올 거야, 윌리? | Will you come, Will? | Will you come, Will?",
            "a word beside it in capitals | 윌리=Wil / 윌리=Will | 올 거야, 윌리? | WILL you come, Will? | WILL you come, Will?",
            "a name in a longer run of katakana | カール=Carl / カール=Karl | カールパパだ | It is Papa Karl | It is Papa Carl",
            "the name twice | 윌리=Wil / 윌리=Will | 윌리! 윌리! | Will! Will! | Wil! Wil!",
            "two terms of one spelling | 윌리=Wil, 빌리=Wil / 윌리=Will, 빌리=Will | 윌리와 빌리 | Will and Will | Wil and Wil",
            "a name left, and one put as it | 가나=Bora, 다라=Cora / 가나=Ara, 다라=Bora | 가나 다라 | Ara, Bora, Bora | Ara, Bora, Bora",
        ],
    )
    fun `a name is respelled only as often as its original has it, in a spelling of the same shape`(
        case: String,
        names: String,
        original: String,
        answer: String,
        shown: String,
    ) {
        shown(names, original, answer, "en") shouldBe shown
    }

    // "a" is a word of its own there
    @Test
    fun `an article is English alone`() {
        shown("레온=Leon / 레온=Reon", "레온에게", "Dio la espada a Reon.", "es") shouldBe "Dio la espada a Leon."
    }

    // Names there are met inside other words, so a longer one nobody learned is told by the original
    @ParameterizedTest(name = "{0} into {1}")
    @CsvSource(
        delimiter = '|',
        value = [
            "beside a word holding it | zh-CN | 화평=和萍 / 화평=和平 | 화평은 세계 평화를 바란다 | 和平希望世界和平 | 和平希望世界和平",
            "alone | zh-CN | 화평=和萍 / 화평=和平 | 화평이 왔다 | 和平来了 | 和萍来了",
            "longer, learned | zh-CN | カール=卡爾, カールマン=卡尔曼 / カール=卡尔, カールマン=卡尔曼 | カールマンとカール | 卡尔曼和卡尔 | 卡尔曼和卡爾",
            "longer, learned, alone | zh-CN | カール=卡爾, カールマン=卡尔曼 / カール=卡尔, カールマン=卡尔曼 | カールマンだ | 是卡尔曼 | 是卡尔曼",
            "longer, learned, put another way | zh-CN | 레온=雷欧, 레온하트=里昂哈特 / 레온=里昂, 레온하트=里昂哈特 | 레온하트가 왔다 | 里昂·哈特来了 | 里昂·哈特来了",
            "longer, not learned | zh-CN | カール=卡爾 / カール=卡尔 | カールマンだ | 是卡尔曼 | 是卡尔曼",
            "longer, not learned, beside it | zh-CN | カール=卡爾 / カール=卡尔 | カールマンとカール | 卡尔曼和卡尔 | 卡尔曼和卡尔",
            "Annette learned | ja | Ann=あん, Annette=アンネット / Ann=アン, Annette=アンネット | Ann met Annette | アンはアンネットに会った | あんはアンネットに会った",
            "Annette alone, learned | ja | Ann=あん, Annette=アンネット / Ann=アン, Annette=アンネット | Annette | アンネット | アンネット",
            "Annette not learned | ja | Ann=あん / Ann=アン | Annette | アンネット | アンネット",
            "Annette not learned, beside it | ja | Ann=あん / Ann=アン | Ann met Annette | アンはアンネットに会った | アンはアンネットに会った",
            "Annette learned | zh-CN | Ann=安恩, Annette=安妮特 / Ann=安妮, Annette=安妮特 | Ann met Annette | 安妮见安妮特 | 安恩见安妮特",
            "Annette not learned | zh-CN | Ann=安恩 / Ann=安妮 | Annette | 安妮特 | 安妮特",
            "Annette learned | th | Ann=อันนา, Annette=แอนเน็ตต์ / Ann=แอน, Annette=แอนเน็ตต์ | Ann met Annette | แอนพบแอนเน็ตต์ | อันนาพบแอนเน็ตต์",
            "Annette not learned | th | Ann=อันนา / Ann=แอน | Annette | แอนเน็ตต์ | แอนเน็ตต์",
            "Annette not learned, beside it | th | Ann=อันนา / Ann=แอน | Ann met Annette | แอนพบแอนเน็ตต์ | แอนพบแอนเน็ตต์",
            "a title more | ja | Tanaka=田中さん / Tanaka=田中 | Tanaka! | 田中君！ | 田中君！",
        ],
    )
    fun `a script without spaces takes a spelling where its original has the name standing alone`(
        case: String,
        to: String,
        names: String,
        original: String,
        answer: String,
        shown: String,
    ) {
        shown(names, original, answer, to) shouldBe shown
    }

    // A balloon's lines break inside a word, and only a page's do
    @ParameterizedTest(name = "a page: {0}")
    @CsvSource("true, Leon!", "false, Reon!")
    fun `a term is met across a line break on a page alone`(isPage: Boolean, shown: String) {
        shown("레온=Leon / 레온=Reon", "레\n온!", "Reon!", "en", isPage) shouldBe shown
    }

    @Test
    fun `a word of a page's original ends at its space`() {
        shown("Ann=あん / Ann=アン", "Ann etched it", "アンが刻んだ", "ja", isPage = true) shouldBe "あんが刻んだ"
    }
}
