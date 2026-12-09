package reikai.novel.translate.engine

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** What Reikai reads out of an AI engine's answer. */
class AiEngineAnswerTest {

    @Test
    fun `an answer given in two objects, the names after the translations, is read whole`() {
        val sent = listOf("서윤은 문을 열었다.", "\"누구세요?\"")
        val answer = """
            {"translations": ["Seoyun opened the door.", "\"Who is it?\""]}

            {"names": [{"source": "서윤", "target": "Seoyun", "kind": "character"}]}
        """.trimIndent()

        val read = AiEngine.contractAnswer(answer, sent)

        read.texts shouldBe listOf("Seoyun opened the door.", "\"Who is it?\"")
        read.names.map { it.source to it.target } shouldBe listOf("서윤" to "Seoyun")
    }

    @Test
    fun `an answer written with unquoted keys is still read`() {
        val answer = """{regions: [{box: [55, 673, 494, 708], text: "減少生命財產的損害", translation: "Reduce the damage"}]}"""

        val read = AiEngine.answerObject(answer)

        read["regions"].toString() shouldBe
            """[{"box":[55,673,494,708],"text":"減少生命財產的損害","translation":"Reduce the damage"}]"""
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource("length, 2", "stop, 1")
    fun `an answer cut at its cap is asked for once more`(finish: String, asks: Int) = runTest {
        var asked = 0

        AiEngine.answerOf {
            asked++
            """{"choices": [{"message": {"content": "{}"}, "finish_reason": "$finish"}]}"""
        }

        asked shouldBe asks
    }
}
