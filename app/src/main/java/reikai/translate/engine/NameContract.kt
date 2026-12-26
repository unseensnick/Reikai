package reikai.translate.engine

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import reikai.translate.SpeechMarks
import reikai.translate.engine.NetworkTranslationEngine.Answer
import reikai.translate.engine.TranslationResult.Broken
import java.text.Normalizer

/**
 * What [AiContract] asks and reads for a list of names ([TranslationRequest.byName]), each answer under the name itself.
 * Names are too short for their lengths to tell a merge, so nothing but the name ties an answer to it: one that is in
 * any doubt is left out, never given to another.
 */
internal object NameContract {

    const val CONTRACT = """

The input is a JSON array of names, each the name of one chapter on its own. Translate each one and reply with only a JSON object, with no other text and no code fence: {"translations": {"<name>": "<translation>", ...}}, holding every name of the input, written exactly as it is there, with the translation of that name alone. Never join two names into one."""

    fun input(names: List<String>): String = engineJson.encodeToString(names.map(SpeechMarks::bare).distinct())

    /**
     * [reply]'s answer to each of [request]'s names, null where it has none to trust. One that is no JSON, or was [cut],
     * keeps the lines that are whole; with none it is no answer.
     */
    fun answerOf(reply: String, request: TranslationRequest, cut: Boolean): Answer {
        val text = reply.replace(AiContract.thinking, "").replace(AiContract.fence, "").trim()
        val names = request.texts.map(SpeechMarks::bare)
        val whole = if (cut) null else objectOf(text)
        val given = whole ?: linesOf(text, names)
        require(whole != null || given.isNotEmpty()) { "No translations in the answer" }
        val trusted = tied(names, untangled(text, names, given))
        return Answer(
            texts = request.texts.map { name ->
                trusted[SpeechMarks.bare(name)]?.let { SpeechMarks.onto(it, name, request.from, request.to) }
            },
            broken = if (whole != null) {
                null
            } else if (cut) {
                Broken.CUT_OFF
            } else {
                Broken.MISQUOTED
            },
        )
    }

    // Strictly alone: read leniently, a line in curly quotes would take the ones after it
    private fun objectOf(text: String): Map<String, String>? = runCatching {
        val answer = engineJson.parseToJsonElement(
            text.substring(text.indexOf('{'), text.lastIndexOf('}') + 1),
        ).jsonObject
        (answer["translations"] as? JsonObject ?: answer)
            .mapNotNull { (name, line) -> line.stringOrNull()?.let { name to it } }.toMap()
    }.getOrNull()

    /**
     * The lines of a broken object that are whole: a name that was sent where a line starts, a JSON string, and right
     * after it the next name that was sent or the object's end, as a quote inside a line would pass for its end.
     */
    private fun linesOf(text: String, names: List<String>): Map<String, String> {
        if (!opening.matchesAt(text, 0)) return emptyMap()
        val name = names.distinct().joinToString("|", "(", ")") { Regex.escape(engineJson.encodeToString(it)) }
        val end = """\s*(?:,\s*$name\s*:|,?\s*\}\s*(?:[,\}]|$))"""
        val line =
            Regex(
                """(?<=\{\s{0,$MOST_SPACE}|["“”l]\s{0,$MOST_SPACE},\s{0,$MOST_SPACE})$name\s*:\s*("(?:[^"\\]|\\.)*")(?=$end)""",
            )
        return line.findAll(text).mapNotNull { found ->
            runCatching {
                engineJson.decodeFromString<String>(found.groupValues[1]) to
                    engineJson.decodeFromString<String>(found.groupValues[2])
            }.getOrNull()
        }.toMap()
    }

    // [given] without a name it gives twice, one a line holds in quotes of its own, and that line, but where the line's own
    // name quotes it too
    private fun untangled(text: String, names: List<String>, given: Map<String, String>): Map<String, String> {
        val inside = given.mapValues { (name, line) ->
            names.filter {
                quoted(it).containsMatchIn(line) &&
                    !quoted(it).containsMatchIn(name)
            }
        }
        val swallowed = inside.values.flatten().toSet()
        return given.filterKeys { name ->
            name !in swallowed && inside.getValue(name).isEmpty() &&
                Regex("""(?<!\\)${Regex.escape(engineJson.encodeToString(name))}\s*:""").findAll(text).count() < 2
        }
    }

    private fun quoted(name: String) = Regex("""["“”]${Regex.escape(name)}["“”]\s*:""")

    // By the name as sent, then by one written with other widths or spaces, where no other name sent reads the same
    private fun tied(names: List<String>, given: Map<String, String>): Map<String, String> {
        val alike = names.distinct().groupBy(::plain)
        val left = (given.keys - names.toSet()).groupBy(::plain)
        return names.distinct().mapNotNull { name ->
            val key = name.takeIf { it in given }
                ?: left[plain(name)]?.singleOrNull()?.takeIf { alike.getValue(plain(name)).size == 1 }
            key?.let { name to given.getValue(it) }
        }.toMap()
    }

    private fun plain(name: String) = Normalizer.normalize(name, Normalizer.Form.NFKC).filterNot(Char::isWhitespace)

    /** Whether [answer] is [name] still, but for width, spaces and punctuation. */
    fun isSame(name: String, answer: String) = bare(name) == bare(answer)

    private fun bare(text: String) = plain(text).replace(punctuation, "")

    private val punctuation = Regex("""[\p{P}\p{S}]""")

    private val opening = Regex("""\{\s*(?:"translations"\s*:\s*\{\s*)?"""")

    // A lookbehind takes no open end
    private const val MOST_SPACE = 40
}
