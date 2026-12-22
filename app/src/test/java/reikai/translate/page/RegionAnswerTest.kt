package reikai.translate.page

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** One judgement of a page region's answer, the same for every read of a page and every target. */
class RegionAnswerTest {

    @ParameterizedTest(name = "{0} answered {1} into {2}: {3}")
    @CsvSource(
        delimiter = '|',
        nullValues = ["null"],
        value = [
            "先輩 | null | en | GARBLED",
            "先輩 | '' | en | UNANSWERED",
            "先輩 | 先輩 | en | UNANSWERED",
            "先輩, 待って | Senpai, 待って | en | UNANSWERED",
            "先輩 | Senpai | en | ANSWERED",
            "... | ... | en | NO_TEXT",
            "ーー! | ーー! | en | NO_TEXT",
            "・・・ | ・・・ | en | NO_TEXT",
            "先輩 | 先輩 | ja | UNANSWERED",
            "せんぱい | 先輩 | ja | ANSWERED",
            "선배 | 先輩 | ja | ANSWERED",
            "선배 | 선배님 | ja | UNANSWERED",
            "先輩 | 前辈 | zh | ANSWERED",
            "先輩 | せんぱい | zh | UNANSWERED",
            "先輩 | Senpai | zh | ANSWERED",
        ],
    )
    fun `a region's answer is judged the same way for every read and target`(
        original: String,
        answer: String?,
        to: String,
        judged: RegionAnswer,
    ) {
        RegionAnswer.judge(original, answer, to) shouldBe judged
    }

    // A leftover of the original's letters earns a read again, but only no answer at all keeps the page undrawn
    @ParameterizedTest(name = "{0} answered {1}: missing {2}")
    @CsvSource(
        delimiter = '|',
        value = [
            "先輩 | '' | true",
            "先輩 | 先輩 | true",
            "先輩, 待って | Senpai, 待って | false",
            "... | '' | false",
            "ーー! | ーー! | false",
        ],
    )
    fun `only an answer that gives the original nothing keeps a page from being drawn`(
        original: String,
        answer: String,
        missing: Boolean,
    ) {
        RegionAnswer.missing(original, answer) shouldBe missing
    }
}
