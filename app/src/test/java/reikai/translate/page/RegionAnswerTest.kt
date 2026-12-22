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
            "先輩 | 先輩 | ja | ANSWERED",
            "中村 | 中村 | zh | ANSWERED",
            "ドキドキ | ドキドキ | zh | UNANSWERED",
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

    // A leftover of the original's letters earns a read again, but only no answer at all keeps the page undrawn; a Han
    // name handed back is an answer on a page translated into a language written in Han, as for novels
    @ParameterizedTest(name = "{0} answered {1} into {2}: missing {3}")
    @CsvSource(
        delimiter = '|',
        value = [
            "先輩 | '' | en | true",
            "先輩 | 先輩 | en | true",
            "中村 | 中村 | zh | false",
            "先輩 | 先輩 | ja | false",
            "ドキドキ | ドキドキ | zh | true",
            "先輩, 待って | Senpai, 待って | en | false",
            "... | '' | en | false",
            "ーー! | ーー! | en | false",
        ],
    )
    fun `only an answer that gives the original nothing keeps a page from being drawn`(
        original: String,
        answer: String,
        to: String,
        missing: Boolean,
    ) {
        RegionAnswer.missing(original, answer, to) shouldBe missing
    }
}
