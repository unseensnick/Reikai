package reikai.translate.page

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class ReadingVoteTest {

    /** Python difflib's opcodes on random strings (`scripts/reading_vote_fixtures.py`), which the spike voted by. */
    @Test
    fun `the matching gives difflib's own opcodes`() {
        val cases = Json.parseToJsonElement(javaClass.getResource("/reading-vote/difflib-opcodes.json")!!.readText())
            .jsonArray.map { it.jsonObject }

        val mismatched = cases.filter { case ->
            val a = case.getValue("a").jsonPrimitive.content
            val b = case.getValue("b").jsonPrimitive.content
            val expected = case.getValue("ops").jsonArray.map { op ->
                val parts = op.jsonArray
                listOf(parts[0].jsonPrimitive.content) + (1..4).map { parts[it].jsonPrimitive.int.toString() }
            }
            val ops = ReadingVote.opcodes(a.codePoints().toArray(), b.codePoints().toArray()).map {
                listOf(it.tag.name.lowercase(), "${it.aStart}", "${it.aEnd}", "${it.bStart}", "${it.bEnd}")
            }
            ops != expected
        }

        mismatched shouldBe emptyList()
    }

    // As the spike's suspects() answers on the same strings
    // Expected values from Python's difflib.SequenceMatcher(None, a, b, autojunk=False).ratio()
    @ParameterizedTest(name = "{0} against {1}")
    @CsvSource(
        "懇請大家持續給予, 籲請大家持續給予, 0.875",
        "アイウエオ, カキクケコ, 0.0",
        "ダメ, ダメダメ, 0.6666666666666666",
        "'', '', 1.0",
    )
    fun `the likeness of two readings is difflib's ratio`(a: String, b: String, ratio: Double) {
        ReadingVote.similarity(a, b) shouldBe (ratio plusOrMinus 1e-12)
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "all agree, こんにちは世界, こんにちは世界, こんにちは世界, ''",
        "both read another character, サイファーだ, サーファーだ, サーファーだ, イ",
        "one recogniser alone disagrees, サイファーだ, サーファーだ, サイファーだ, ''",
        "both lack a character the engine read, 海へ行こうよ, 海へ行こよ, 海へ行こよ, う",
        "both lack two characters inside, 海へ行こうよね今日, 海へ行よね今日, 海へ行よね今日, こう",
        "both lack three characters inside, 海へ行こうかよね, 海へ行よね, 海へ行よね, ''",
        "both lack the last character, 今日は晴れです, 今日は晴れで, 今日は晴れで, ''",
        "both stop short as a cut crop does, 今日は晴れです, 今日は晴, 今日は晴れ, ''",
        "they disagree in different places, 東京へ行きたい, 東京へ行きだい, 東京ヘ行きたい, ''",
        "both read nothing, 東京へ, '', '', ''",
        "both read two characters another way, 大丈夫ですか, 大丈犬でずか, 大丈犬でずか, 夫す",
        "punctuation and long vowel marks count for nothing, サーファー！, サファ, サファ, ''",
    )
    fun `a character is suspect only where both recognisers read it another way`(
        case: String,
        vision: String,
        recogniser: String?,
        mangaOcr: String?,
        suspect: String?,
    ) {
        val read = ReadingVote.normalized(vision)

        ReadingVote.suspects(vision, recogniser.orEmpty(), mangaOcr.orEmpty())
            .joinToString("") { String(Character.toChars(read[it])) } shouldBe suspect.orEmpty()
    }
}
