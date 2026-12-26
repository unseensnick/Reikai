package reikai.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class EchoedAnswersTest {

    // The language ML Kit names for each answer
    private val identified = mapOf(
        "Le soir, après la pluie, Mira s'apprêtait à fermer la porte du jardin." to "fr",
        "Mira hesitated for a moment before nodding to him." to "en",
        // What ML Kit really answers, which only the length floor keeps from counting as an echo
        "Mr. Kim" to "ar-Latn",
        "第二天早上，莱昂把一张旧地图摊在桌上。地图上画着一口井。" to "zh",
    )
    private val echoes = EchoedAnswers { text -> identified[text] }

    @ParameterizedTest(name = "{0} -> {1}, {2} into {3}: {4}")
    @CsvSource(
        delimiter = '|',
        value = [
            "2화 오래된 지도 | 2화 오래된 지도 | ko | en | true",
            "아침이 되자 레온은 낡은 지도 한 장을 탁자 위에 펼쳤다. | same | ko | en | true",
            "レオンは「OK」と答えた。 | same | ja | en | true",
            "Мира никогда не видела такого колодца. | same | ru | en | true",
            "Le soir, après la pluie, Mira s'apprêtait à fermer la porte du jardin. | same | fr | en | true",
            "Mira hesitated for a moment before nodding to him. | same | auto | en | false",
            "Mr. Kim | same | ko | en | false",
            "HP 100/100 | same | ko | en | false",
            "... | same | ko | en | false",
            "2화 오래된 지도 | Episode 2: An Old Map | ko | en | false",
            "2화 오래된 지도 | same | ja | ko | false",
            "Leon | same | en | ko | false",
            "레온은 낡은 지도를 펼쳤다. | same | ko | ja | true",
            "第二天早上，莱昂把一张旧地图摊在桌上。地图上画着一口井。 | same | zh | ja | true",
            "He bowed to his 선배 and left the garden. | same | en | en | false",
            "ーー! | same | ja | en | false",
            "ーー!本当? | same | ja | en | true",
            "第一話「起業」 | 第一话「起业」 | ja | en | true",
            "第一話「起業」 | 第一话「起业」 | ja | zh | false",
            "𠮷野家の朝 | 吉野家の朝 | ja | en | true",
            "黒の剣士 | 黑の剑士 | ja | zh | false",
            "第一話「起業」 | 第二话「起业」 | ja | en | false",
            "第一話 | 第一话「起业」 | ja | en | false",
        ],
    )
    fun `an answer counts as an echo only when it is its source left untranslated`(
        source: String,
        answer: String,
        from: String,
        to: String,
        echo: Boolean,
    ) = runTest {
        echoes.isEcho(source, if (answer == "same") source else answer, from, to) shouldBe echo
    }

    // The user's names swapped in before sending, so an echo hands back the swapped text; a unit of names only is
    // answered with that text, which identification may misread (as German here)
    @ParameterizedTest(name = "{0} sent as {1}, answered {2}: kept {3}")
    @CsvSource(
        delimiter = '|',
        value = [
            "레온은 낡은 지도를 펼쳤다. | Leon은 낡은 지도를 펼쳤다. | Leon은 낡은 지도를 펼쳤다. | false",
            "레온은 낡은 지도를 펼쳤다. | Leon은 낡은 지도를 펼쳤다. | 레온은 낡은 지도를 펼쳤다. | false",
            "레온은 낡은 지도를 펼쳤다. | Leon은 낡은 지도를 펼쳤다. | Leon spread out the old map. | true",
            "엘리자베스 | Elizabeth von Heartfield-Argentum | Elizabeth von Heartfield-Argentum | true",
            "レオンは話した。 | Leonは話した。 | Leonは话した。 | false",
        ],
    )
    fun `an answer echoing the text as sent, names swapped in, is dropped too`(
        source: String,
        sent: String,
        answer: String,
        kept: Boolean,
    ) = runTest {
        val left = EchoedAnswers { "de" }.usable(mapOf(source to answer), "ko", "en") { sent }

        (source in left) shouldBe kept
    }

    // One stored or handed back in marks again (ッ for っ) is no answer in words, nor a line skipped
    @ParameterizedTest(name = "{0} answered {1}, {2} into {3}: {4}")
    @CsvSource(
        delimiter = '|',
        nullValues = ["none"],
        value = [
            "「……っ！」 | 「……っ！」 | ja | en | 「……！」",
            "「……っ！」 | 「……ッ！」 | auto | en | 「……！」",
            "「……っ！」 | Ngh! | ja | en | Ngh!",
            "「……っ！」 | 「……っ！」 | ja | ja | 「……っ！」",
            "ㅡㅡ | ㅡㅡ | ko | ko | ㅡㅡ",
            "あっ！ | あっ！ | ja | en | none",
        ],
    )
    fun `a line of sound marks handed back as marks counts as its punctuation`(
        source: String,
        answer: String,
        from: String,
        to: String,
        usable: String?,
    ) = runTest {
        echoes.usable(mapOf(source to answer), from, to)[source] shouldBe usable
    }
}
