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

    // A formatting tag as a model writes one it was not given: capitals, attributes and no number too
    private val loose = Regex(
        "<\\s*(/?)\\s*([a-z]+)\\d*(?:\\s+[a-z-]+\\s*=\\s*(?:\"[^\"]*\"|'[^']*'|[^\\s<>]+))*\\s*>",
        RegexOption.IGNORE_CASE,
    )

    private const val BRACKETS = "<>＜＞〈〉《》【】[]［］〔〕‹›"

    /**
     * [answer] without the formatting tags [unit] does not have, their words kept: a model told of tags writes some
     * onto plain lines. Only an element closed somewhere in the answer goes, since bracketed words (`<s1>`) never are,
     * and nothing does where the unit's own words hold brackets, which may come back as any. [unit]'s own tags stay, to
     * be checked. No words run together in a [spaced] script, and no space is doubled or left before a full stop.
     */
    fun withoutInvented(unit: String, answer: String, spaced: Boolean): String {
        if (tag.replace(unit, "").any { it in BRACKETS }) return answer
        val own = tag.findAll(unit).map { it.groupValues[2] }.toSet()
        fun elementOf(m: MatchResult) = m.groupValues[2].lowercase()
            .takeIf { it in FORMATTING && tag.matchEntire(m.value)?.groupValues?.get(2) !in own }
        val closed = loose.findAll(answer).filter { it.groupValues[1].isNotEmpty() }.mapNotNull(::elementOf).toSet()
        val marked = loose.replace(answer) { m ->
            if (elementOf(m) in closed) (if (m.groupValues[1].isEmpty()) OPENED else CLOSED).toString() else m.value
        }
        return removed.replace(marked) { m ->
            val space = m.value.filterNot { it == OPENED || it == CLOSED }
            val before = marked.getOrNull(m.range.first - 1)
            val after = marked.getOrNull(m.range.last + 1)
            when {
                before == null || after == null -> ""
                '\n' in space -> space
                after in STOPS && m.value.last() == CLOSED -> ""
                space.isNotEmpty() -> space.take(1)
                spaced && "$CLOSED$OPENED" in m.value && after.isLetterOrDigit() &&
                    (before.isLetterOrDigit() || before in STOPS) -> " "
                else -> ""
            }
        }
    }

    // Where a tag was taken off, by noncharacters no text holds, with the space around it
    private const val OPENED = '\uFDD0'
    private const val CLOSED = '\uFDD1'
    private val removed = Regex("[\\s\\p{Z}]*[$OPENED$CLOSED][\\s\\p{Z}$OPENED$CLOSED]*")
    private const val STOPS = ".,!?;:…)"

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
