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
            one left open | 그는 떠났다. | <b1>He left. | He left.
            beside its own | <b1>그는</b1> 떠났다. | <b1>He</b1> <i2>left</i2>. | <b1>He</b1> left.
            its own doubled | <b1>그는</b1> 떠났다. | <b1>He</b1> <b1>left</b1>. | <b1>He</b1> <b1>left</b1>.
            another number than its own | <b1>그는</b1> 떠났다. | <b2>He</b2> left. | He left.
            one its text spells | <${TagMarkup.WORD_JOINER}b1> 태그 | the <b1> tag | the <b1> tag
            words no element is named by | <레벨5> 달성 | <level5> reached | <level5> reached""",
    )
    fun `an answer loses the tags its line does not have and keeps the words`(
        case: String,
        unit: String,
        answer: String,
        kept: String,
    ) {
        TagMarkup.withoutInvented(unit, answer) shouldBe kept
    }
}
