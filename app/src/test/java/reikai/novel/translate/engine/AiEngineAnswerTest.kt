package reikai.novel.translate.engine

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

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
}
