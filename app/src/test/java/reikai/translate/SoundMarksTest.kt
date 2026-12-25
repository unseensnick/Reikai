package reikai.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** Which lines hold no word at all, and what they read as; a real word taken for one would never be translated. */
class SoundMarksTest {

    // DASH stands for the dash a mark drawing a sound out becomes
    @ParameterizedTest(name = "{0} into {1}: {2}")
    @CsvSource(
        delimiter = '|',
        nullValues = ["none"],
        value = [
            "「……っ！」 | en | 「……！」",
            "ッ！！ | en | ！！",
            "ｯ! | en | !",
            "……っ゛！ | en | ……！",
            "「……っ！」 | zh-Hans | 「……！」",
            "「……っ！」 | ko | 「……！」",
            "っ | en | …",
            "「ッッ」 | en | 「…」",
            "<b1>っ</b1>！ | en | <b1></b1>！",
            "<b1>「っ」</b1> | en | <b1>「…」</b1>",
            "ー | en | DASH",
            "「ーっ！」 | en | 「DASH！」",
            "ㅡㅡ! | en | DASHDASH!",
            "ㅡ! | ja | DASH!",
            "っ！ | ja | none",
            "ー | ja | none",
            "あ | en | none",
            "あっ！ | en | none",
            "ぁ…… | en | none",
            "え？ | en | none",
            "うん | en | none",
            "ん | en | none",
            "네 | en | none",
            "ㅋㅋㅋ | en | none",
            "ㅡ쾅! | en | none",
            "一 | en | none",
            "𠮟っ | en | none",
            "3ー1 | en | none",
            "①ー② | en | none",
            "Aっ | en | none",
            "っ\u200B | en | …\u200B",
            "\uFEFFッ | en | \uFEFF…",
            "っ\uFE0F | en | …\uFE0F",
            "っ\u0001 | en | …\u0001",
            "~ | en | none",
            "...！ | en | none",
            "゛ | en | none",
        ],
    )
    fun `only a line of marks alone reads as its punctuation`(text: String, to: String, answer: String?) {
        SoundMarks.answerTo(text, to) shouldBe answer?.replace("DASH", "\u2014")
    }
}
