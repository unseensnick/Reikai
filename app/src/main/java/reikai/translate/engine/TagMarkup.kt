package reikai.translate.engine

import org.jsoup.parser.Parser

/**
 * A unit's numbered tags (`<b1>`) in the markup an engine's own mode keeps, and back. The text between them is
 * escaped going out and unescaped once on the way back, so nothing reaches the kernel entity-escaped.
 */
object TagMarkup {

    /** The elements a unit's inline formatting is written in, so the names a numbered tag can have. */
    val FORMATTING = setOf("b", "strong", "i", "em", "u", "s", "a", "small", "mark", "sup", "sub", "span")

    /** Put after the `<` of a tag the text itself spells, unseen, so it is never taken for one of the unit's. */
    const val WORD_JOINER = '\u2060'

    private const val NAME = "[a-z]+(\\d+)"

    /** A numbered tag, the one grammar every reader of the tags shares: whether it closes, its name, its number. */
    val tag = Regex("<(/?)($NAME)>")
    private val htmlTag = Regex("<span data-t=\"($NAME)\">|</span>")

    /** For DeepL's XML tag handling: the tags as they are, which are valid element names. */
    fun toXml(unit: String): String = escaped(unit) { m -> m.value }

    fun fromXml(answer: String): String = unescaped(answer)

    /** For an HTML mode: each tag as a span carrying its name, since an HTML mode keeps only HTML elements. */
    fun toHtml(unit: String): String =
        escaped(unit) { m -> if (m.groupValues[1].isEmpty()) "<span data-t=\"${m.groupValues[2]}\">" else "</span>" }

    fun fromHtml(answer: String): String {
        val open = ArrayDeque<String>()
        val tagged = htmlTag.replace(answer) { m ->
            val name = m.groupValues[1]
            if (name.isNotEmpty()) {
                open.addLast(name)
                "<$name>"
            } else {
                open.removeLastOrNull()?.let { "</$it>" }.orEmpty()
            }
        }
        return unescaped(tagged)
    }

    /**
     * [answer] without the formatting tags [unit] does not have, their words kept: a model told of tags writes some
     * onto plain lines. A tag [unit] has, or spells in its words, stays, to be checked, and so does what no formatting
     * is named (`<level5>` for `<레벨5>`), which is words.
     */
    fun withoutInvented(unit: String, answer: String): String {
        val own = tag.findAll(unit.replace(WORD_JOINER.toString(), "")).map { it.groupValues[2] }.toSet()
        return tag.replace(answer) { m ->
            val name = m.groupValues[2]
            if (name in own || name.trimEnd(Char::isDigit) !in FORMATTING) m.value else ""
        }
    }

    /** [unit] with the text between its tags put through [transform], each tag kept, or written by [tagAs]. */
    fun mapText(unit: String, tagAs: (MatchResult) -> String = { it.value }, transform: (String) -> String): String {
        val out = StringBuilder()
        var from = 0
        for (m in tag.findAll(unit)) {
            out.append(transform(unit.substring(from, m.range.first))).append(tagAs(m))
            from = m.range.last + 1
        }
        return out.append(transform(unit.substring(from))).toString()
    }

    private fun escaped(unit: String, tagAs: (MatchResult) -> String) = mapText(unit, tagAs, ::escape)

    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /** Entities decoded, the kernel's tags kept: a decoded `&lt;b1&gt;` would read as a tag, so it is unescaped piecewise. */
    private fun unescaped(answer: String) = mapText(answer) { Parser.unescapeEntities(it, false) }
}
