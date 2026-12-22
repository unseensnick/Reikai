package reikai.translate.engine

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** What Reikai reads out of an AI engine's answer. */
class AiEngineAnswerTest {

    private val regionList = AiEngine.BareList("regions") { it is JsonObject }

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
    @CsvSource(
        delimiter = '|',
        value = [
            "a bare list | [{\"text\": \"a\"}, {\"text\": \"b\"}] | regions | [{\"text\":\"a\"},{\"text\":\"b\"}]",
            "a fenced bare list | ```json [{\"text\": \"a\"}] ``` | regions | [{\"text\":\"a\"}]",
            "the object asked for | {\"regions\": [{\"text\": \"a\"}]} | regions | [{\"text\":\"a\"}]",
            "a bracket in prose before the object | See [1]: {\"regions\": [{\"text\": \"a\"}]} | regions | [{\"text\":\"a\"}]",
            "another list of objects inside the object | {\"names\": [{\"text\": \"a\"}]} | regions | null",
            "a bare list with no list key | [{\"regions\": [{\"text\": \"a\"}]}] | '' | [{\"text\":\"a\"}]",
            "a bare list with unquoted keys | [{text: \"a\"}] | regions | [{\"text\":\"a\"}]",
            "two objects with unquoted keys | {regions: [{text: \"a\"}]} {names: []} | '' | [{\"text\":\"a\"}]",
        ],
    )
    fun `an answer that is the bare list the object holds is read as the object`(
        case: String,
        answer: String,
        list: String,
        regions: String,
    ) {
        AiEngine.answerObject(answer, regionList.takeIf { list.isNotEmpty() })["regions"].toString() shouldBe regions
    }

    // Before a bare list was read, such an answer was refused and the page asked again; it still is
    @Test
    fun `a bare list of anything but the items asked for is refused, so the answer is asked for again`() {
        shouldThrow<IllegalArgumentException> { AiEngine.answerObject("""["Hola", "Yes"]""", regionList) }
    }

    @Test
    fun `an item of the contract's answer that is not text leaves its unit unanswered`() {
        AiEngine.contractAnswer("""[1]""", listOf("x")).texts shouldBe listOf(null)
    }

    @Test
    fun `an answer keyed by the ids sent keeps every unit it answered, a gap between them left unanswered`() {
        AiEngine.contractAnswer("""{"translations": {"1": "A B", "3": "C"}}""", listOf("a", "b", "c")).texts shouldBe
            listOf("A B", null, "C")
    }

    // Ids are read only where each names one unit sent: one never sent shifts every one after it, and one given twice
    // answers a unit two ways
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "an id given twice | {\"translations\": {\"1\": \"A\", \"1\": \"B\", \"3\": \"C\"}}",
            "numbered from 0 | {\"translations\": {\"0\": \"A\", \"1\": \"B\", \"2\": \"C\"}}",
            "an id past the last | {\"translations\": {\"1\": \"A\", \"2\": \"B\", \"4\": \"C\"}}",
            // One string split in two and the rest numbered on: nothing missing, one id too many
            "split then numbered on | {\"translations\": {\"1\": \"A\", \"2\": \"A2\", \"3\": \"B\", \"4\": \"C\"}}",
        ],
    )
    fun `an answer whose ids cannot be matched to the units sent is unreadable`(case: String, answer: String) {
        shouldThrow<IllegalArgumentException> { AiEngine.contractAnswer(answer, listOf("a", "b", "c")) }
    }

    // Five units of four letters, each answered in eight: an answer as long as two units' is a merge, which leaves the
    // unit after it out, or, numbered on, the last one; from a merge on nothing is kept as any one unit's translation
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "the last unit dropped | 1=Aaaaaaaa;2=Bbbbbbbb;3=Cccccccc;4=Dddddddd | Aaaaaaaa,Bbbbbbbb,Cccccccc,Dddddddd,-",
            "a unit dropped between | 1=Aaaaaaaa;2=Bbbbbbbb;4=Dddddddd;5=Eeeeeeee | Aaaaaaaa,Bbbbbbbb,-,Dddddddd,Eeeeeeee",
            "merged in place | 1=Aaaaaaaa;2=Bbbbbbbb Cccccccc;4=Dddddddd;5=Eeeeeeee | Aaaaaaaa,-,-,Dddddddd,Eeeeeeee",
            "merged then numbered on | 1=Aaaaaaaa;2=Bbbbbbbb Cccccccc;3=Dddddddd;4=Eeeeeeee | Aaaaaaaa,-,-,-,-",
        ],
    )
    fun `units left out are each a gap, and a merge is never kept as one unit's translation`(
        case: String,
        given: String,
        texts: String,
    ) {
        val sent = listOf("가나다라", "마바사아", "자차카타", "파하가나", "다라마바")
        val ids = given.split(";").joinToString(",") { "\"${it.substringBefore("=")}\": \"${it.substringAfter("=")}\"" }

        val read = AiEngine.contractAnswer("""{"translations": {$ids}}""", sent).texts

        read shouldBe texts.split(",").map { it.takeUnless { t -> t == "-" } }
    }

    @Test
    fun `a bare list of translations is read as the contract's answer`() {
        AiEngine.contractAnswer("""["Kazu, are you okay?", "Yeah."]""", listOf("カズ、大丈夫か？", "うん。")).texts shouldBe
            listOf("Kazu, are you okay?", "Yeah.")
    }

    // A charging engine's cut-off answer fails rather than paying for it again unasked
    @ParameterizedTest(name = "finish {0}, re-asks {1}: asked {2}, fails {3}")
    @CsvSource("length, true, 2, false", "stop, true, 1, false", "length, false, 1, true", "stop, false, 1, false")
    fun `an answer cut at its cap is asked for once more only where the engine may re-ask`(
        finish: String,
        reasks: Boolean,
        asks: Int,
        fails: Boolean,
    ) = runTest {
        var asked = 0

        val failed = runCatching {
            AiEngine.answerOf(reasks) {
                asked++
                """{"choices": [{"message": {"content": "{}"}, "finish_reason": "$finish"}]}"""
            }
        }.exceptionOrNull() as? TranslationFailure

        (asked to failed?.code) shouldBe (asks to TranslationResult.ErrorCode.BAD_ANSWER.takeIf { fails })
    }

    @ParameterizedTest(name = "{0}: learned {3}")
    @CsvSource(
        "a name in what was sent, 金田, Kaneda, true",
        "one character, 金, Gold, false",
        "longer than a name, 金田金田金田金田金田金田金田金田金田金田金田金田金田金田金田金田金田金田金田金田金, Kaneda, false",
        "spelled as itself, Kaneda, Kaneda, false",
        "spelled as itself in other letters, Kaneda, kaneda, false",
        "not in what was sent, 山本, Yamamoto, false",
    )
    fun `a learned name is kept only as long as a name, spelled other than itself, from what was sent`(
        case: String,
        source: String,
        target: String,
        learned: Boolean,
    ) {
        val answer = Json.parseToJsonElement(
            """{"names": [{"source": "$source", "target": "$target", "kind": "character"}]}""",
        ).jsonObject

        // Every case's source but the last is in what was sent, so each is kept or dropped by its own rule
        val sent = "金田が来た。Kaneda came. 金田金田金田金田金田金田金田金田金田金田金田金田金田金田金田金田金田金田金田金田金"
        AiEngine.learnedNames(answer, sent).isNotEmpty() shouldBe learned
    }
}
