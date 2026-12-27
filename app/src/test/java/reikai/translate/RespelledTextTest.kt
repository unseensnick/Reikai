package reikai.translate

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.NameSpellings
import reikai.domain.translate.groupSpellings
import kotlin.random.Random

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
            "레온을 봤다 | I saw Reon. | I saw Leon.",
            "레<b1>온</b1>을 봤다 | I saw <b1>Reon</b1>. | I saw <b1>Leon</b1>.",
            "그를 봤다 | I saw Reon. | I saw Reon.",
            "도온, 가지 마! | Don't go, Don! | Don't go, Dawn!",
            "도온, 가지 마! | Don’t go, Don! | Don’t go, Dawn!",
            "도온의 검 | It is Don's sword | It is Dawn's sword",
            "도온이 말하길 | says Don'll go | says Don'll go",
            "레온을 봤다 | I saw Re<b1>on</b1> | I saw Re<b1>on</b1>",
            "이리, 나야 | it is me, I | it is me, I",
            "레온을 봤다 | I saw Reonard and Reon | I saw Reonard and Leon",
            "레온 하트 | It is Reon Hart, or Reon | It is Reon Hart, or Leon",
            "레온 하트 | It is <b1>Reon</b1> Hart, or <i2>Reon</i2> | It is <b1>Reon</b1> Hart, or <i2>Leon</i2>",
            "레온 상회 | It is Tom & Reon, says Reon | It is Tom & Reon, says Leon",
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
            "a surname more | 독자=Kim Dokja / 독자=Dok-ja | 독자! | It is Kim Dok-ja | It is Kim Dok-ja",
            "a title more | 레나=Lady Elena / 레나=Elaina | 레나 | It is Lady Elaina | It is Lady Elaina",
            "an honorific more | 다나카=Tanaka-san / 다나카=Tanaka | 다나카 | It is Tanaka-sensei | It is Tanaka-sensei",
            "a hyphen alone | 독자=Dokja / 독자=Dok-ja | 독자! | It is Dok-ja! | It is Dokja!",
            "another part of the name | 독자=Dokja / 독자=Kim | 독자가 왔다 | Then Kim Dokja came. | Then Kim Dokja came.",
            "other parts, as many | 레온=Leon Hart / 레온=Lord Reon | 레온이 왔다 | Then Lord Reon Hart came. | Then Lord Reon Hart came.",
            "each part near | 레온=Leon Hart / 레온=Reon Hert | 레온 | Then Reon Hert came. | Then Leon Hart came.",
            "one letter with a full stop | 제이=K. / 제이=j. | 제이 | I saw J. Smith and j. Smith | I saw J. Smith and j. Smith",
            "a longer run of katakana | カール=Carl / カール=Karl | カールパパだ | It is for Papa Karl | It is for Papa Carl",
            "the name twice | 윌리=Wil / 윌리=Will | 윌리! 윌리! | you, Will, and you, Will! | you, Wil, and you, Wil!",
            "two of one spelling | 윌리=Wil, 빌리=Wil / 윌리=Will, 빌리=Will | 윌리와 빌리 | it is Will and Will | it is Wil and Wil",
            "a name left, and one put as it | 가나=Rina, 다라=Nina / 가나=Lina, 다라=Rina | 가나 다라 | it is Lina, Rina, Rina | it is Lina, Rina, Rina",
            // What the text holds in the shown spelling, and in capitals, stands for the name too
            "the shown spelling there | 메이=Mei / 메이=May | 메이, 들어와도 돼? | May Mei come in? | May Mei come in?",
            "the shown spelling there, mid sentence | 메이=Mei / 메이=May | 메이가 왔다 | so Mei, in May | so Mei, in May",
            "each spelling, the name twice | 메이=Mei / 메이=May | 메이는 메이다 | so Mei, or May | so Mei, or Mei",
            "the shown one beside a word | 윌리=Wil / 윌리=Will | 올 거야, 윌리? | Will you come, Wil? | Will you come, Wil?",
            "all in capitals | 마르크=Marc / 마르크=Mark | 두고 봐, 마르크! | MARK MY WORDS, MARC! | MARK MY WORDS, MARC!",
            "one in capitals | 마르크=Marc / 마르크=Mark | 마르크! | MARK my words, I told Mark! | MARK my words, I told Mark!",
            "an article | 이안=Ian / 이안=An | 이안이 먹었다 | An apple was eaten by Ian. | An apple was eaten by Ian.",
            // The name dropped or put another way, and an ordinary word in its place
            "at the start | 메이=Mei / 메이=May | 메이가 들어와도 돼? | May she come in? | May she come in?",
            "at the start, and as a name | 윌리=Wil / 윌리=Will | 윌리! 올 거야, 윌리? | Will you come, Will? | Will you come, Will?",
            "after a sentence | 메이=Mei / 메이=May | 메이? | She is here. May she? | She is here. May she?",
            "in quotes | 메이=Mei / 메이=May | 메이? | she said, 'May I?' | she said, 'May I?'",
            "after a dash | 메이=Mei / 메이=May | 메이? | well - May I come? | well - May I come?",
            "on a new line | 메이=Mei / 메이=May | 메이? | she asked~May I come? | she asked~May I come?",
            "in a heading | 메이=Mei / 메이=May | 메이 | What May Come of It | What May Come of It",
            "in a heading of two | 마르크=Marc / 마르크=Mark | 마르크 | The Mark | The Mark",
            "a shout | 윌리=Wil / 윌리=Will | 윌리 | you WILL come | you WILL come",
            "in lower case | 윌리=Wil / 윌리=Will | 윌리에게 | I will ask Will | I will ask Wil",
            "a spelling in lower case | 의지=Wil / 의지=will | 의지 | he will come | he will come",
            "two names shown as one | 윌리=Wil, 빌리=Wil / 윌리=Will, 빌리=Whil | 윌리와 빌리 | it is Will and Whil | it is Wil and Wil",
            "two names, one spelled so by its own | 윌리=Wil, 빌리=Wil / 윌리=Wil, 빌리=Whil | 윌리와 빌리 | it is Wil and Whil | it is Wil and Wil",
            "beside I | 레온=Leon / 레온=Reon | 레온 | now I'm Reon, I | now I'm Leon, I",
            "two words at the start | 독자=Kim Dokja / 독자=Kim Dokcha | 독자 | Kim Dokcha came. | Kim Dokja came.",
            "two words, one a name | 독자=Dokja kim / 독자=Dokcha kim | 독자 | Dokcha kim came. | Dokcha kim came.",
        ],
    )
    fun `a name is respelled only where the text shows it is the name`(
        case: String,
        names: String,
        original: String,
        answer: String,
        shown: String,
    ) {
        shown(names, original, answer.replace('~', '\n'), "en") shouldBe shown.replace('~', '\n')
    }

    // Capitals tell a name only where nothing else is written with one
    @ParameterizedTest(name = "into {0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "es | 레온=Leon / 레온=Reon | Dio la espada a Reon. | Dio la espada a Leon.",
            "de | 레온=Leon / 레온=Reon | Er ist es, Reon. | Er ist es, Reon.",
            "de-AT | 레온=Leon / 레온=Reon | Er ist es, Reon. | Er ist es, Reon.",
            "ja | 레온=レオーン / 레온=レオン | レオンハルトが来た | レオンハルトが来た",
            "zh-CN | 레온=和萍 / 레온=和平 | 他希望世界和平 | 他希望世界和平",
            "ko | 레온=리온 / 레온=레온 | 그는 레온 | 그는 레온",
            // A small i has a dotted capital there
            "tr | 레온=Dilen / 레온=Dilin | DİLİN kim, dedi Dilin | DİLİN kim, dedi Dilin",
        ],
    )
    fun `a language is respelled where its capitals tell a name`(
        to: String,
        names: String,
        answer: String,
        shown: String,
    ) {
        shown(names, "레온", answer, to) shouldBe shown
    }

    // Lines of words that are names too, in every order: whatever stands where, one that has its names is right already
    @Test
    fun `a text holding the shown spelling as often as its original holds the name never changes`() {
        val random = Random(7)
        val words = listOf("May", "may", "MAY", "Mei", "I", "saw", "he", "Then", "The", "in", "come")
        val ends = listOf(" ", " ", " ", ", ", ". ", "! ", " - ", "\n", " \"")
        repeat(5_000) {
            val answer = List(random.nextInt(2, 9)) { words.random(random) + ends.random(random) }.joinToString("")
            val held = Regex("\\bMei\\b").findAll(answer).count()
            val original = List(random.nextInt(0, held + 1)) { "메이" }.joinToString(" ")

            withClue("$original | $answer") {
                shown("메이=Mei / 메이=May", original, answer, "en") shouldBe answer
            }
        }
    }

    // A balloon's lines break inside a word, and a recogniser gives a letter in more than one width; only a page's do
    @ParameterizedTest(name = "{0}, a page: {1}")
    @CsvSource("레/온, true, Leon", "레/온, false, Reon", "ﾚｵﾝ, true, Leon", "ﾚｵﾝ, false, Reon")
    fun `a term is met as a page's reading has it on a page alone`(original: String, isPage: Boolean, shown: String) {
        val names = "레온=Leon, レオン=Leon / 레온=Reon, レオン=Reon"

        shown(names, original.replace('/', '\n'), "It is Reon", "en", isPage) shouldBe "It is $shown"
    }
}
