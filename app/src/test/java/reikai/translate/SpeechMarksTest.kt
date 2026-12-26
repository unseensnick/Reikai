package reikai.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** What of a line of speech an AI engine is sent; its answer in each language's marks is SpeechAnswerTest's. */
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
            // ” faces either way by language, so it comes off only with its “
            "“是的。 | “是的。",
            "„Tak.” | „Tak.”",
            "”Ja.” | ”Ja.”",
            "他说：”是的。” | 他说：”是的。”",
            "\"네.\" | \"네.\"",
            "«Oui.» | «Oui.»",
            "「」 | 「」",
            "はい | はい",
        ],
    )
    fun `the marks round a whole line are left off what is sent`(line: String, sent: String) {
        SpeechMarks.bare(line) shouldBe sent
    }

    @ParameterizedTest(name = "{0} answered {1} into {2}")
    @CsvSource(
        delimiter = '|',
        value = [
            "「ドーガ、です」 | ドーガ、です | en",
            "「ドーガ、です」 | “ドーガ、です” | en",
            "「起業の話」 | 起业の话 | en",
            "“Je ne sais vraiment pas du tout.” | Je ne sais vraiment pas du tout. | de",
        ],
    )
    fun `speech handed back untranslated is its own line again, which the echo check refuses`(
        line: String,
        answer: String,
        to: String,
    ) {
        SpeechMarks.onto(answer, line, "auto", to) shouldBe line
    }

    // Outside Robolectric the Android version reads as 0
    @Test
    fun `on an Android with no locale data to ask, an answer takes the curly pair`() {
        SpeechMarks.onto("Ja.", "「はい」", "ja", "de") shouldBe "“Ja.”"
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
