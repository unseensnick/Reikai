package reikai.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** What of a line of speech an AI engine is sent, and what its answer reads as with the marks back on. */
class SpeechMarksTest {

    @ParameterizedTest(name = "{0} is sent as {1}")
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '~',
        value = [
            "「はい。これは？」 | はい。これは？",
            "『はい』 | はい",
            "“是的。” | 是的。",
            "＂네.＂ | 네.",
            // Over paragraphs: the first never closed, the last never opened
            "「それから、こちらは記章です。 | それから、こちらは記章です。",
            "陛下はおっしゃっておりました」 | 陛下はおっしゃっておりました",
            "「『剣』は「それ」だ」 | 『剣』は「それ」だ",
            "「それは『剣』 | それは『剣』",
            "<i1>「はい」</i1> | <i1>はい</i1>",
            "「<b1>は</b1>い」 | <b1>は</b1>い",
            // Marks that stand round a part of it, or that no model misquotes
            "「A」とB「C」 | 「A」とB「C」",
            "「A」と言った | 「A」と言った",
            "彼は「A」 | 彼は「A」",
            "＂A＂ ＂B＂ | ＂A＂ ＂B＂",
            "＂A | ＂A",
            "\"네.\" | \"네.\"",
            "«Oui.» | «Oui.»",
            "「」 | 「」",
            "はい | はい",
        ],
    )
    fun `the marks round a whole line are left off what is sent`(line: String, sent: String) {
        SpeechMarks.bare(line) shouldBe sent
    }

    // [answer] to the bare line, NB a space that does not break
    @ParameterizedTest(name = "{0} answered {1} into {2}: {3}")
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '~',
        value = [
            "「はい」 | Yes. | en | “Yes.”",
            "「はい | Yes. | en | “Yes.",
            "はい」 | Yes. | en | Yes.”",
            "はい | “Yes.” | en | “Yes.”",
            "「はい」 | Oui. | fr | «NBOui.NB»",
            "「はい」 | Ja. | de | „Ja.“",
            "「はい」 | Да. | ru | «Да.»",
            "「はい」 | 是。 | zh-Hans | “是。”",
            "「はい」 | 是。 | zh-Hant | 「是。」",
            "“是。” | はい。 | ja | 「はい。」",
            // The model's own quotes give way to them, and quotes inside stay
            "「はい」 | “Yes.” | en | “Yes.”",
            "「はい」 | \"Yes.\" | en | “Yes.”",
            "「はい | “Yes.” | en | “Yes.",
            "「はい」 | „Ja.“ | de | „Ja.“",
            "「はい」 | “A” and “B” | en | ““A” and “B””",
            // Its tags stay round the marks
            "<i1>「はい」</i1> | <i1>Yes.</i1> | en | <i1>“Yes.”</i1>",
            "「<b1>は</b1>い」 | <b1>Ye</b1>s. | en | <b1>“Ye</b1>s.”",
            // Handed back untranslated it is the line itself, which the echo check refuses; a name or a pause is no echo
            "「ドーガ、です」 | ドーガ、です | en | 「ドーガ、です」",
            "「ドーガ、です」 | “ドーガ、です” | en | 「ドーガ、です」",
            "“Je ne sais vraiment pas du tout.” | Je ne sais vraiment pas du tout. | de | “Je ne sais vraiment pas du tout.”",
            "「Rudeus！」 | Rudeus！ | en | “Rudeus！”",
            "「……」 | …… | en | “……”",
        ],
    )
    fun `an answer takes the reading language's marks where its line had marks`(
        line: String,
        answer: String,
        to: String,
        read: String,
    ) {
        SpeechMarks.onto(answer, line, "auto", to) shouldBe read.replace("NB", "\u00A0")
    }

    // Marks round nothing would pass for an answer
    @ParameterizedTest(name = "answered ''{0}''")
    @CsvSource(quoteCharacter = '~', value = ["~~", "“”", "~ ~"])
    fun `a blank answer stays blank`(answer: String) {
        SpeechMarks.onto(answer, "「はい」", "ja", "en") shouldBe ""
    }

    @ParameterizedTest(name = "{0} rewritten as {1}: {2}")
    @CsvSource(
        quoteCharacter = '~',
        value = ["“He go home.”, He went home., “He went home.”", "「He go.」, “He went.”, 「He went.」"],
    )
    fun `a rewrite keeps the line's own marks`(line: String, answer: String, read: String) {
        SpeechMarks.onto(answer, line, "en", "en") shouldBe read
    }
}
