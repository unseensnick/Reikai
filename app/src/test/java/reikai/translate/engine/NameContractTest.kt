package reikai.translate.engine

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource

/** A list of chapter names asked in one request: each answer goes to its own name, or to none. */
class NameContractTest {

    private fun namesOf(names: String) = names.split('/')

    private fun request(names: List<String>) = TranslationRequest(names, "ja", "en", byName = true)

    private fun read(names: List<String>, answer: String, cut: Boolean = false) =
        NameContract.answerOf(answer, request(names), cut)

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "each by its own name | 序章/終章 | {'translations': {'終章': 'End', '序章': 'Start'}} | Start/End",
            "with no wrapper | 序章/終章 | {'序章': 'Start', '終章': 'End'} | Start/End",
            "in a code fence | 序章 | ```json {'translations': {'序章': 'Start'}} ``` | Start",
            "other width and spaces | 第2話　塔/終章 | {'translations': {'第2話 塔': 'Tower', '終章': 'End'}} | Tower/End",
            "exact before alike | 第1話/第１話 | {'translations': {'第１話': 'Wide', '第1話': 'Slim'}} | Slim/Wide",
            "alike to two names | 第 1話/第１話 | {'translations': {'第1話': 'One'}} | -/-",
            "two keys alike to one name | 第1話 | {'translations': {'第 1話': 'One', '第１話': 'Two'}} | -",
            "a name left out | 序章/終章 | {'translations': {'終章': 'End'}} | -/End",
            "a name written otherwise | 序章/終章 | {'translations': {'序幕': 'Start', '終章': 'End'}} | -/End",
            "a name nobody sent | 序章 | {'translations': {'序章': 'Start', '間章': 'Middle'}} | Start",
            "by number and not by name | 序章/終章 | {'translations': {'1': 'Start', '2': 'End'}} | -/-",
            "one name given twice | 序章/終章 | {'translations': {'序章': 'A', '序章': 'B', '終章': 'End'}} | -/End",
            "no text | 序章/終章 | {'translations': {'序章': null, '終章': 'End'}} | -/End",
            "a line in curly quotes | 序章/終章 | {'translations': {'序章': “Start”, '終章': 'End'}} | -/End",
            "in simplified characters | 第一話「起業」/間話「戦場」 | {'translations': {'第一话「起业」': 'Start', '间话「战场」': 'Field'}} | Start/Field",
            "simplified, in another order | 第一話「起業」/間話「戦場」 | {'translations': {'间话「战场」': 'Field', '第一话「起业」': 'Start'}} | -/-",
            "simplified, one of them left out | 終章/第一話「起業」/塔 | {'translations': {'終章': 'End', '第一话「起业」': 'Start'}} | End/-/-",
            "simplified, like two names | 炎の剣/水の剣 | {'translations': {'火の剑': 'Fire', '水の剣': 'Water'}} | -/Water",
            "simplified, of another number | 第一話「起業」/塔 | {'translations': {'第二话「起业」': 'Start', '塔': 'Tower'}} | -/Tower",
            "simplified, with another word in kana | 剣と「まほう」/塔 | {'translations': {'剑と「まもの」': 'Sword', '塔': 'Tower'}} | -/Tower",
            "simplified, with more after it | 第一話/塔 | {'translations': {'第一话「起业」': 'Start', '塔': 'Tower'}} | -/Tower",
            "simplified, in another order with a kana lost | 黒犬/白い猫 | {'translations': {'白猫': 'Cat', '黑狗': 'Dog'}} | -/-",
            "alone, a part of it miswritten | 第八十一話「シルフィの過去」 | {'translations': {'第八十一话「シル菲の过去」': 'Past'}} | Past",
            "alone, of another number | 第八十一話「シルフィの過去」 | {'translations': {'第八十二話「シルフィの過去」': 'Past'}} | -",
            "alone, another name | 第一話「起業」 | {'translations': {'error': 'Refused'}} | -",
            "alone, an error in its own script | 起業 | {'translations': {'错误了': 'Refused'}} | -",
            "alone, with much more after it | 塔の上 | {'translations': {'塔の上: a note from the model': 'Tower'}} | -",
            "two, one of them miswritten | 「シルフィ」/塔 | {'translations': {'「シル菲」': 'Sylphy', '塔': 'Tower'}} | -/Tower",
            "simplified, one of them with no text | 第一話「起業」/第二話 | {'translations': {'第一话「起业」': 'Start', '第二话': null}} | Start/-",
            "sent twice | 序章/序章 | {'translations': {'序章': 'Start'}} | Start/Start",
        ],
    )
    fun `an answer goes to the name it is given under`(case: String, names: String, answer: String, texts: String) {
        val read = read(namesOf(names), answer.replace('\'', '"'))

        read.texts shouldBe texts.split('/').map { it.takeIf { it != "-" } }
        read.broken shouldBe null
    }

    // The line after a broken one is told by a name that was sent, or by the object's end
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "cut in a line | true | {'translations': {'序章': 'Start', '間章': 'Mid', '終章': 'E | Start/Mid/-",
            "cut after a line, which may go on | true | {'translations': {'序章': 'Start', '間章': 'Mid' | Start/-/-",
            "cut in the next name | true | {'translations': {'序章': 'Start', '間章': 'Mid', '終 | Start/-/-",
            "a quote inside a line | false | {'translations': {'序章': 'The 'Start'', '間章': 'Mid', '終章': 'End'}} | -/Mid/End",
            "a neighbour swallowed | false | {'translations': {'序章': 'Start, “間章”: Mid', '終章': 'End',}} | -/-/End",
            "a name nobody sent after a line | false | {'translations': {'序章': 'Start', '幕間': 'x', '間章': 'Mid', '終章': 'End',}} | -/Mid/End",
        ],
    )
    fun `a broken answer keeps only the lines that are whole`(
        case: String,
        cut: Boolean,
        answer: String,
        texts: String,
    ) {
        val read = read(listOf("序章", "間章", "終章"), answer.replace('\'', '"'), cut)

        read.texts shouldBe texts.split('/').map { it.takeIf { it != "-" } }
        read.broken shouldBe if (cut) TranslationResult.Broken.CUT_OFF else TranslationResult.Broken.MISQUOTED
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("damages")
    fun `no name takes another's answer wherever the reply is damaged`(
        damage: String,
        change: (String, Int) -> String,
    ) {
        val whole = engineJson.encodeToString(mapOf("translations" to LINES))

        val wrong = whole.indices.flatMap { at ->
            val texts = runCatching { read(LINES.keys.toList(), change(whole, at), cut = true).texts }.getOrNull()
            LINES.values.zip(texts.orEmpty()).filter { (own, read) -> read != null && read.isOtherThan(own) }
        }

        wrong shouldBe emptyList()
    }

    // A character of the line itself may be the one damaged; what is another's is not its own but for that one
    @Test
    fun `a quoted name inside another's title costs neither`() {
        val names = listOf("Alicia", "\"Alicia\": el regreso")
        val reply = """{"translations": {"Alicia": "Alicia", "\"Alicia\": el regreso": "\"Alicia\": The Return"}}"""

        read(names, reply).texts shouldBe listOf("Alicia", "\"Alicia\": The Return")
    }

    private fun String.isOtherThan(own: String) =
        (LINES.values - own).any { it in this } ||
            commonPrefixWith(own).length + commonSuffixWith(own).length < own.length - 1

    @Test
    fun `a broken answer with nothing whole in it is refused`() {
        shouldThrow<IllegalArgumentException> { read(listOf("序章"), """{"translations": {"序章": "St""", cut = true) }
    }

    @Test
    fun `a name in quotes of its language is sent bare and gets them back`() {
        NameContract.input(listOf("「ただいま」", "序章")) shouldBe """["ただいま","序章"]"""
        read(listOf("「ただいま」"), """{"translations": {"ただいま": "I'm home"}}""").texts shouldBe listOf("“I'm home”")
    }

    private companion object {
        val LINES = mapOf("序章" to "Start", "序章 二" to "Second", "第3話 “影”" to "\"Shadow\" 3", "終章" to "Final")

        @JvmStatic
        fun damages() = listOf<Pair<String, (String, Int) -> String>>(
            "cut" to { reply, at -> reply.take(at) },
            "a character dropped" to { reply, at -> reply.removeRange(at, at + 1) },
            "a quote put in" to { reply, at -> reply.take(at) + '"' + reply.drop(at) },
        ).map { (name, change) -> arrayOf(name, change) }
    }
}
