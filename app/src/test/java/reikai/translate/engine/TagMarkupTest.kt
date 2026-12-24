package reikai.translate.engine

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class TagMarkupTest {

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
            a line with none | 그는 떠났다. | <b1>He</b1> <i2>left</i2>. | He left.
            closed without its number | 그는 | <b1>He</b> | He
            opened in capitals | 그는 | <B1>He</b1> | He
            opened with an attribute | 그는 | <b1 class="x">He</b1> | He
            never numbered | 그는 | <b>He</b> | He
            beside its own | <b1>그는</b1> 떠났다. | <b1>He</b1> <i2>left</i2>. | <b1>He</b1> left.
            its own doubled | <b1>그는</b1> 떠났다. | <b1>He</b1> <b1>left</b1>. | <b1>He</b1> <b1>left</b1>.
            its own closed without its number | <b1>그는</b1> 떠났다. | <b1>He</b> left. | <b1>He left.
            another number than its own | <b1>그는</b1> 떠났다. | <b2>He</b2> left. | He left.""",
    )
    fun `an answer loses the tags its line does not have and keeps the words`(
        case: String,
        unit: String,
        answer: String,
        kept: String,
    ) {
        TagMarkup.withoutInvented(unit, answer, spaced = true) shouldBe kept
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
            a tag the text spells | <${TagMarkup.WORD_JOINER}b1>태그<${TagMarkup.WORD_JOINER}/b1> | the <b1>tag</b1>
            angle brackets | 〈s1〉 단계 〈/s1〉 | <s1> stage </s1>
            wide brackets | ＜a1＞ 시작 ＜/a1＞ | <a1> starts </a1>
            title brackets | 《마크》 | <mark>Mark</mark>
            square brackets | 【B】랭크 | <B>rank</b>
            words in no bracket, never closed | S1 단계 시작 | <s1> stage starts
            words no element is named by | 레벨5 달성 | <level5>reached</level5>""",
    )
    fun `words in brackets are never taken for a tag`(case: String, unit: String, answer: String) {
        TagMarkup.withoutInvented(unit, answer, spaced = true) shouldBe answer
    }

    @ParameterizedTest(name = "{0}, spaced {1}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
            two words touching | true | <b1>One</b1><i2>Two</i2> | One Two
            two sentences touching | true | <b1>One.</b1><i2>Two.</i2> | One. Two.
            two words of a script without spaces | false | <b1>一</b1><i2>二</i2> | 一二
            part of a word | true | un<b1>believ</b1>able | unbelievable
            spaces inside the tag | true | He <b1> left </b1>. | He left.
            a space before the next word | true | <b1>He </b1> left | He left
            spaces at both ends | true | <b1> He </b1> | He
            a line break | true | '<b1>He</b1>

<b1>left</b1>' | 'He

left'""",
    )
    fun `the words a tag is taken off stay spaced`(case: String, spaced: Boolean, answer: String, kept: String) {
        TagMarkup.withoutInvented("그는 떠났다", answer, spaced) shouldBe kept
    }
}
