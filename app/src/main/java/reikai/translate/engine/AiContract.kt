package reikai.translate.engine

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import reikai.domain.translate.CHARACTER_KIND
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.TranslationPrompt
import reikai.translate.ChapterTranslationService
import reikai.translate.ChapterTranslationService.Companion.sameLanguage
import reikai.translate.SpeechMarks
import reikai.translate.engine.NetworkTranslationEngine.Answer
import reikai.translate.engine.TranslationResult.Broken
import reikai.translate.engine.TranslationResult.ErrorCode
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln

/**
 * What every engine that takes a prompt is asked and how its answer is read, one contract for all: the texts under
 * their ids, the names and context beside them, and each translation read back by its id.
 */
object AiContract {

    /** The one list an object holds under [key], which an answer may give bare: it counts if every item [holds]. */
    class BareList(val key: String, val holds: (JsonElement) -> Boolean)

    // Sent only with a text that holds a tag: a model told of tags copies the example onto plain lines
    private const val TAGS = "\nText such as <b1>...</b1> or <i2>...</i2> marks formatting: keep every such tag, " +
        "with the same name and number, around the words that carry it in your translation, each one closed " +
        "and nested as in the input."

    // Not in a rewrite, whose input is already in the target language: it would contradict a prompt asking to smooth
    // every line, so what changes is the prompt's to say
    private const val UNCHANGED = "\nA string already in the target language is returned unchanged."

    /**
     * Appended after the user's prompt, where no edit reaches it, so no prompt can break the answer's shape. In no
     * key ([reikai.translate.ChapterTranslator.inputsOf]), so a change of its words asks for nothing again.
     */
    const val CONTRACT = """

The input is a JSON object of strings, each under its own id. Translate each one and reply with only a JSON object, with no other text and no code fence: {"translations": {"1": "...", ...}}, holding every id of the input with the translation of its own string. Never join two strings under one id, even where they read as one sentence."""

    /** [CONTRACT] for a rewrite (Improve), which answers under the same JSON field. */
    const val REWRITE_CONTRACT = """

The input is a JSON object of strings, each under its own id. Rewrite each one as asked above and reply with only a JSON object, with no other text and no code fence: {"translations": {"1": "...", ...}}, holding every id of the input with the rewrite of its own string. Never join two strings under one id, even where they read as one sentence."""

    /** How [spellings] starts, so a question can be told apart from the names it lists. */
    const val SPELLINGS = "\nSpell these names as given:\n"

    // The character kind is the one the glossary offers to a series' character sheet (CHARACTER_KIND)
    const val NAMES = """
Also add "names" to the object: the proper names the strings contain (characters, places, families or households, organisations, events), each as {"source": the spelling in the input, "target": your spelling, "kind": "$CHARACTER_KIND", "place", "family", "organisation" or "event"}."""

    const val CONTEXT_LEAD = "For context only, do not translate:\n"
    const val CONTEXT_TRANSLATED = "\nAs translated so far:\n"

    /** The text before a batch, then its translation where every unit of it has one, so the two read as a pair. */
    fun contextOf(context: List<ContextUnit>): String? {
        if (context.isEmpty()) return null
        val translations = context.map { it.translation }.takeIf { all -> all.none { it == null } }
        return CONTEXT_LEAD + context.joinToString("\n") { it.text } +
            translations?.let { CONTEXT_TRANSLATED + it.joinToString("\n") }.orEmpty()
    }

    /**
     * The JSON object a model answered with: a reasoning block and anything around the outermost braces dropped.
     * An answer in several objects one after another, as some models give the names after the translations, is
     * read as one, the first of each key kept. Where the object asked for holds one list, an answer that is that
     * bare list (as Qwen4 gives a page's regions) is read as the object, if [list] says its items are the list's.
     */
    fun answerObject(answerText: String, list: BareList? = null): JsonObject {
        val text = answerText.replace(thinking, "")
        list?.let { bareList(text, it) }?.let { return it }
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        require(start in 0..<end) { "No JSON object in the answer" }
        val whole = text.substring(start, end + 1)
        return runCatching { engineJson.parseToJsonElement(whole).jsonObject }.getOrElse { error ->
            (parsed(whole) as? JsonObject)?.let { return it }
            val parts = objectsIn(whole).map { parsed(it) as? JsonObject }
            if (parts.size < 2 || null in parts) throw error
            val merged = LinkedHashMap<String, JsonElement>()
            parts.filterNotNull().forEach { part ->
                part.forEach { (key, value) -> merged.putIfAbsent(key, value) }
            }
            JsonObject(merged)
        }
    }

    /** A page's answer as [answerObject] reads it, its [curlyValue]s mended, null where it holds no object to read. */
    fun answerObjectOrNull(answerText: String, list: BareList? = null): JsonObject? = try {
        answerObject(answerText.replace(curlyValue, ::straightened), list)
    } catch (_: IllegalArgumentException) {
        null
    }

    // The marks are the line's own only as a pair inside a JSON quote, as [misquoted] reads a chapter's
    private fun straightened(value: MatchResult): String {
        val (key, opened, open, words, close, closed) = value.destructured
        if (open.isEmpty() && close.isEmpty()) return value.value
        val own = open.isNotEmpty() && close.isNotEmpty() && (opened.isNotEmpty() || closed.isNotEmpty())
        return if (own) "$key\"$open$words$close\"" else "$key\"$words\""
    }

    // One field's value with a curly quote at an end, no quote inside it, up to the next key or its object's end: nothing
    // sound JSON reads as, but for a brace after a quote in a line's words
    private val curlyValue = Regex(
        """((?<!\\)"\w+"\s*:\s*)("?)(“?)([^"“”]*)(”?)("?)(?=\s*(?:,\s*"\w+"\s*:|\}\s*(?:[,\]\}`]|$)))""",
    )

    // Any item: one that is not text is read as that unit left unanswered (contractAnswer)
    private val translationList = BareList("translations") { true }

    // An answer whose first bracket opens a list that parses whole, of the items asked for; a list of anything else
    // (a page's lines as bare strings) is left to the object reading, which refuses it, so it is asked again
    private fun bareList(text: String, list: BareList): JsonObject? {
        val start = text.indexOf('[')
        val brace = text.indexOf('{')
        val end = text.lastIndexOf(']')
        if (start !in 0..<end || brace in 0..<start) return null
        val array =
            (parsed(text.substring(start, end + 1)) as? JsonArray)?.takeIf { it.all(list.holds) } ?: return null
        return JsonObject(mapOf(list.key to array))
    }

    // Strictly, then leniently, as a model writing JavaScript rather than JSON leaves its keys unquoted; null when
    // neither reads it
    private fun parsed(text: String): JsonElement? = runCatching { engineJson.parseToJsonElement(text) }
        .recoverCatching { lenientJson.parseToJsonElement(text) }.getOrNull()

    private val lenientJson = Json(engineJson) { isLenient = true }

    // The top-level {...} spans of text, in order, braces inside strings ignored
    private fun objectsIn(text: String): List<String> {
        val spans = mutableListOf<String>()
        var depth = 0
        var from = 0
        var inString = false
        var escaped = false
        text.forEachIndexed { i, c ->
            when {
                escaped -> escaped = false
                inString && c == '\\' -> escaped = true
                c == '"' -> inString = !inString
                inString -> Unit
                c == '{' -> if (depth++ == 0) from = i
                c == '}' && depth > 0 -> if (--depth == 0) spans += text.substring(from, i + 1)
            }
        }
        return spans
    }

    private val thinking = Regex("<think>[\\s\\S]*?</think>")

    /** A prompt's placeholders filled for a text from [from] into [to]; the text itself goes apart, so none. */
    fun filled(prompt: String, from: String, to: String): String = prompt
        .replace("{SOURCE_LANG}", languageName(from))
        .replace("{TARGET_LANG}", languageName(to))
        .replace("{TEXT}", "")

    fun instruction(request: TranslationRequest): String = buildString {
        append(filled(request.prompt ?: TranslationPrompt.TRANSLATE_TEXT, request.from, request.to))
        val rewrite = sameLanguage(request.from, request.to)
        append(if (rewrite) REWRITE_CONTRACT else CONTRACT)
        if (request.texts.any(TagMarkup.tag::containsMatchIn)) append(TAGS)
        if (!rewrite) append(UNCHANGED)
        append(spellings(request.terms))
        if (request.learnNames) append(NAMES)
    }

    /** [terms] as a prompt lists them, each source with the spelling to give it; empty for none. */
    fun spellings(terms: List<Pair<String, String>>): String = buildString {
        if (terms.isEmpty()) return@buildString
        append(SPELLINGS)
        terms.forEach { (source, target) -> append(source).append(" = ").append(target).append('\n') }
    }

    /**
     * The names [answer] lists as [NAMES] asks, each kept only if its source is in [sent], the glossary could hold
     * it ([GlossaryTerm.isStorable]), and it is given a spelling other than itself, as a user's own is; a malformed
     * list costs the names and nothing else.
     */
    fun learnedNames(answer: JsonObject, sent: String): List<LearnedName> = runCatching {
        answer["names"]?.jsonArray.orEmpty().mapNotNull { name ->
            val fields = name as? JsonObject ?: return@mapNotNull null
            // A name is learned as words: neither the tags of the text it is in nor those a model invents
            val source = fields["source"]?.stringOrNull()?.replace(TagMarkup.tag, "") ?: return@mapNotNull null
            val target = fields["target"]?.stringOrNull() ?: return@mapNotNull null
            LearnedName(
                source.trim(),
                TagMarkup.cleaned(source, target)?.trim() ?: return@mapNotNull null,
                fields["kind"]?.stringOrNull().orEmpty(),
            )
        }
    }.getOrDefault(emptyList())
        .filter {
            GlossaryTerm(it.source, it.target, it.kind, learned = true).isStorable &&
                !it.target.equals(it.source, ignoreCase = true) && it.source in sent
        }

    fun languageName(code: String): String =
        if (code == ChapterTranslationService.AUTO) {
            "the language it is written in"
        } else {
            Locale.forLanguageTag(code).getDisplayName(Locale.ENGLISH)
        }

    /**
     * [texts] as [CONTRACT] sends them, each under its id, so the answer names which one each translation is. Led by
     * what [request] asks, since a model given bare strings after a context it is not to translate can hand dialogue
     * back as it was. In no key, as no wording around the texts is, or what is paid for would be asked again; nor is
     * a line of speech going without its marks ([SpeechMarks]), which [answerOf] puts back.
     */
    fun contractInput(texts: List<String>, request: TranslationRequest): String {
        val (from, to) = languageName(request.from) to languageName(request.to)
        val lead = if (sameLanguage(request.from, request.to)) {
            "Rewrite each string in $to as asked above:"
        } else {
            "Translate each string from $from to $to:"
        }
        return lead + "\n" +
            engineJson.encodeToString(texts.withIndex().associate { (i, text) -> idOf(i) to SpeechMarks.bare(text) })
    }

    internal fun cutOff() = TranslationFailure(Broken.CUT_OFF.message, ErrorCode.CUT_OFF)

    private fun idOf(index: Int) = (index + 1).toString()

    /**
     * [contractAnswer] of [text] to the [texts] [contractInput] sent for [request], each given its marks; as cut off
     * where a [cut] one gives nothing to keep.
     */
    fun answerOf(texts: List<String>, request: TranslationRequest, cut: Boolean, text: () -> String): Answer = try {
        contractAnswer(text(), texts, cut) { answer, source ->
            SpeechMarks.onto(answer, source, request.from, request.to)
        }
    } catch (e: IllegalArgumentException) {
        throw if (cut) cutOff() else e
    }

    /**
     * An answer's text read as [CONTRACT] asks, for every engine that sends it: a reasoning block and code fences
     * dropped, the object between the first `{` and the last `}` or what is [salvaged] of a broken or [cut] one, and
     * the names [learnedNames] keeps against [sent]. Each of [sent] is read by its id, null where the model left it
     * out, and a merge ([withoutMerges]) null from where it starts. An id never sent, or given twice, makes the answer
     * unreadable, since every id after it may be one off. A list is read by position only where it holds one per text.
     * [mark] writes an answer as its text is marked, before lengths are compared: bare, short speech tells no merge.
     */
    fun contractAnswer(
        answerText: String,
        sent: List<String>,
        cut: Boolean = false,
        mark: (answer: String, text: String) -> String = { answer, _ -> answer },
    ): Answer {
        val reply = answerText.replace(thinking, "")
        var broken: Broken? = null
        val answer = try {
            // A whole draft would read as the answer the cut kept from coming
            require(!cut) { Broken.CUT_OFF.message }
            // Read leniently, a line of one word in curly quotes would pass for an item that is not text
            require(!curlyLine.containsMatchIn(reply)) { Broken.MISQUOTED.message }
            answerObject(answerText, translationList)
        } catch (e: IllegalArgumentException) {
            broken = if (cut) Broken.CUT_OFF else Broken.MISQUOTED
            salvaged(reply, sent.size) ?: if (cut) throw e else answerObject(answerText, translationList)
        }
        // A model may give the ids bare, without the object around them
        val translations = answer["translations"]
            ?: answer.takeIf { it.keys.any { key -> key.toIntOrNull() != null } }
        val texts = when (translations) {
            is JsonObject -> {
                val ids = sent.indices.map(::idOf)
                val given = translations.keys.filter { it.toIntOrNull() != null }
                require(given.all { it in ids }) { "The answer names a text that was not sent" }
                // The parser keeps the last of a repeated key, so a repeat is read from the text it parsed, a draft
                // in the model's thinking left out
                val named = idKey.findAll(reply).map { it.groupValues[1] }.toList()
                require(named.size == named.toSet().size) { "The answer gives one id twice" }
                val read = ids.map { translations[it]?.stringOrNull() }
                // An id only inside another's line, in quotes the model took for the string's own: both lost
                val swallowed = read.map { text ->
                    text?.let(idLike::findAll).orEmpty().map { it.groupValues[NUMBER] }
                        .filter { it in ids && it !in translations }.toList()
                }
                val said = translations.keys + swallowed.flatten()
                val lost = sent.indices.filter { i ->
                    swallowed[i].isNotEmpty() || (broken != null && read[i] == null && idOf(i) in said)
                }
                val marked = read.mapIndexed { i, text -> text?.takeUnless { i in lost }?.let { mark(it, sent[i]) } }
                withoutMerges(marked, sent, lost)
            }
            is JsonArray -> translations.takeIf { it.size == sent.size }
                ?.mapIndexed { i, item -> item.stringOrNull()?.let { mark(it, sent[i]) } }
            else -> null
        }
        requireNotNull(texts) { "No translations in the answer" }
        return Answer(texts, names = learnedNames(answer, sent.joinToString("\n")), broken)
    }

    /**
     * What an answer that is no JSON (a curly quote in place of a line's own, a cut at the length cap) still gives whole,
     * by id, so one broken line costs none of the others paid for; the broken ones null, so their ids are checked too.
     * Null where no line is whole, or the text does not open with the object: a draft, or thinking never closed, may
     * be what it holds. An id where none belongs is inside a line's words, so it and all after it are not trusted.
     */
    private fun salvaged(answerText: String, sent: Int): JsonObject? {
        val text = answerText.replace(fence, "").trim()
        val first = opening.matchAt(text, 0)?.let { it.range.last + 1 } ?: return null
        val given = idLike.findAll(text).toList()
        if (given.firstOrNull()?.range?.first != first) return null
        val ids = given.map { it.groupValues[NUMBER] }
        require(ids.size == ids.toSet().size) { "The answer gives one id twice" }
        val placed = 1 + given.drop(1).takeWhile { it.groupValues[AFTER_A_LINE].isNotEmpty() }.size
        val lines = given.withIndex().associate { (i, id) ->
            val line = if (isStraight(id) && i < placed) {
                wholeString(text, id.range.last + 1) ?: misquoted(text, given, i, sent)
            } else {
                null
            }
            id.groupValues[NUMBER] to (line ?: JsonNull)
        }
        return JsonObject(lines).takeIf { lines.values.any { it != JsonNull } }
    }

    // The JSON string starting at [start], null where it is none, holds an id, or goes on past its quote: half a line
    // with a quote inside would pass for all of it, so the next id or the object's end must follow
    private fun wholeString(text: String, start: Int): JsonElement? {
        var end = start + 1
        while (end < text.length && text[end] != '"') end += if (text[end] == '\\') 2 else 1
        if (text.getOrNull(start) != '"' || end >= text.length || !lineEnd.matchesAt(text, end + 1)) return null
        return text.substring(start, end + 1).takeUnless { idLike.containsMatchIn(it) }?.let(::parsed)
    }

    private fun isStraight(id: MatchResult) = id.groupValues[OPENED] == "\"" && id.groupValues[CLOSED] == "\""

    /**
     * The line of the id [at] in [given] where a curly quote stands for its JSON one: all between it and the next id, or
     * the object's end. Only where the next is the number after it, or it is the last [sent], and the object goes on past
     * its last line to its end, so an id a line quotes or one written wrong, a cut or a line left out gives no half or
     * joined line; null too with a straight quote inside.
     */
    private fun misquoted(text: String, given: List<MatchResult>, at: Int, sent: Int): JsonElement? {
        val objectEnd = curlyEnd.find(text, given.last().range.last + 1) ?: return null
        val id = given[at]
        val number = id.groupValues[NUMBER].toIntOrNull() ?: return null
        val next = given.getOrNull(at + 1)
        val end = if (next == null) {
            objectEnd.range.first.takeIf { number == sent }
        } else {
            next.groups[AFTER_A_LINE]?.range?.first
                ?.takeIf { isStraight(next) && next.groupValues[NUMBER].toIntOrNull() == number + 1 }
        } ?: return null
        val raw = text.substring(id.range.last + 1, end + 1)
        if (raw.length < 2 || raw.first() !in "\"“" || raw.last() !in "\"”" ||
            twoLines.containsMatchIn(raw)
        ) {
            return null
        }
        val straight = SpeechMarks.Ends(raw.first() == '"', raw.last() == '"')
        val words = raw.substring(if (straight.opens) 1 else 0, raw.length - if (straight.closes) 1 else 0)
        if (straightQuote.containsMatchIn(words)) return null
        // At an end with no straight quote, a curly one that pairs with none in the line is the JSON one, as both of a pair
        // round it all are with no straight one at either; any other is the line's own, the JSON one beside it left out
        val curly = SpeechMarks.endsOf(words, '“', '”')
        val own = curly.opens && curly.closes && (straight.opens || straight.closes)
        val from = if (curly.opens && !straight.opens && !own) 1 else 0
        val until = words.length - if (curly.closes && !straight.closes && !own) 1 else 0
        return parsed("\"${words.substring(from, until)}\"")
    }

    // A line opened by a curly quote where its JSON one belongs, which no JSON holds outside a string
    private val curlyLine = Regex("""(?<!\\)"\d+"\s*:\s*“""")

    private val straightQuote = Regex("""(?<!\\)"""")

    // Where one curly line ends and another starts, its id left out
    private val twoLines = Regex("""”\s*,\s*“""")

    // The last line's closing quote, the names or the end of the answer after it: less would let a brace inside pass
    private val curlyEnd = Regex("""["”](?=\s*,?\s*(?:(?:\}\s*,\s*)?"names"\s*:|\}\s*\}\s*$))""")

    // The code fence around an answer
    private val fence = Regex("""^\s*```\w*|```\s*$""")

    // How the object opens, up to its first id. Android refuses a bare brace in a regex
    private val opening = Regex("""\{\s*(?:"translations"\s*:\s*\{\s*)?""")

    // An id as the object gives one, its quotes curly or not, and the end of the line before it where one ends there;
    // inside a string that is whole, straight quotes would be escaped
    private val idLike = Regex("""((?:["“”]|null)\s*,\s*)?(?<!\\)(["“”])(\d+)(["“”])\s*:\s*""")
    private const val AFTER_A_LINE = 1
    private const val OPENED = 2
    private const val NUMBER = 3
    private const val CLOSED = 4

    // The next id, its quotes curly or not, the names, or the object's end
    private val lineEnd = Regex("""\s*(?:,\s*["“”](?:\d+|names)["“”]\s*:|,?\s*\}\s*(?:[,\}]|$))""")

    // A JSON key of digits, not inside a string (where its quotes would be escaped)
    private val idKey = Regex("""(?<!\\)"(\d+)"\s*:""")

    /**
     * [texts] with a merge left unanswered: an answer whose length, at the batch's usual ratio, fits its own unit and
     * the next together better than its own, the next long enough to tell. In place, a missed merge costs one unit
     * read twice and a wrong call a paid answer, so it must be clear; numbered on (the last ids left out, or padded
     * with nothing to read, and the answers after it fitting the unit one further on), a missed merge keeps every
     * later answer one unit off, so fitting better by [CLEARLY] is enough, and a line [lost] there (given, but not to
     * be read) may be the merge itself, so nothing after it is kept. Why: translation.md, "Engines".
     */
    private fun withoutMerges(texts: List<String?>, sent: List<String>, lost: List<Int>): List<String?> {
        val missing = texts.indices.filter { texts[it] == null }
        // Without the tags a model invents, whose length would fit a line to two units and lose the batch
        val worded = texts.mapIndexed { i, text ->
            text?.let { TagMarkup.cleaned(sent[i], it) ?: it }?.takeUnless { it.isBlank() }
        }
        val last = worded.indexOfLast { it != null }
        fun mergedFrom(i: Int, through: Int, clear: Boolean): Boolean {
            val answer = worded[i] ?: return false
            // A short next unit (うん, ……) changes too little to tell a merge from a long answer
            if (i + 1 > texts.indices.last || sent[i + 1].length < maxOf(TELLS, sent[i].length / 2)) return false
            val ratios = texts.indices.filter { it != i && worded[it] != null && sent[it].isNotEmpty() }
                .map { worded[it]!!.length.toDouble() / sent[it].length }.sorted()
            if (ratios.size < 2) return false
            val ratio = (ratios[(ratios.size - 1) / 2] + ratios[ratios.size / 2]) / 2
            fun off(text: String, length: Int) = abs(ln(maxOf(text.length, 1) / (ratio * maxOf(length, 1))))
            var own = off(answer, sent[i].length)
            var merged = off(answer, sent[i].length + sent[i + 1].length)
            (i + 1..through).forEach { j ->
                worded[j]?.let {
                    own += off(it, sent[j].length)
                    merged += off(it, sent[j + 1].length)
                }
            }
            return own - merged > CLEARLY && (!clear || 2 * merged < own)
        }
        // A last line rightly answered blank says nothing of a merge, so there only the lengths do
        val short = missing.any { it > last }
        val shifted = if (last == texts.lastIndex) {
            null
        } else {
            (0..last).firstOrNull { (short && it in lost) || mergedFrom(it, last, clear = false) }
        }
        return texts.mapIndexed { i, text ->
            text.takeUnless {
                (shifted != null && i >= shifted) || (i + 1 in missing && mergedFrom(i, i, clear = true))
            }
        }
    }

    // The fewest characters a next unit needs before a merge with it can be told by length
    private const val TELLS = 4

    // How much worse, as the log of a length ratio (about 1.65 times), an answer must fit its own unit to be a merge;
    // in place it must also fit two units twice as closely
    private const val CLEARLY = 0.5

    /** Counts an answered request and the tokens its `usage` reports under the API's [prompt] and [answer]. */
    internal suspend fun meter(body: String, prompt: String, answer: String) {
        val usage = runCatching { engineJson.parseToJsonElement(body).jsonObject["usage"] as? JsonObject }
            .getOrNull()
        metered(
            (usage?.get(prompt) as? JsonPrimitive)?.content?.toLongOrNull(),
            (usage?.get(answer) as? JsonPrimitive)?.content?.toLongOrNull(),
        )
    }
}
