package reikai.translate.engine

import org.jsoup.parser.Parser
import java.text.Normalizer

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
        "<\\s*(/?)\\s*([a-z]+)(\\d*)(?:\\s+[a-z-]+\\s*=\\s*(?:\"[^\"]*\"|'[^']*'|[^\\s<>]+))*\\s*/?>",
        RegexOption.IGNORE_CASE,
    )

    // A tag's name in brackets of another kind, which may come back as a tag
    private val bracketed = Regex("[〈《【\\[〔‹「『(]\\s*(/?[a-z]+\\d*)\\s*[〉》】\\]〕›」』)]")

    /**
     * [answer] with the formatting tags that are not [unit]'s own taken off, in any spelling, where it both opens and
     * closes the element; null where it is left with one, as it would show in the text. One that [unit]'s words spell,
     * as markup or in brackets, is a word and stays, unless the answer holds that word in brackets too. [unit]'s own
     * tags stay, for [reikai.translate.TranslationSegments.accepts] to check. The model's spacing stays but for a space
     * a removal doubles.
     */
    fun cleaned(unit: String, answer: String): String? {
        val own = tag.findAll(unit).map { it.value }.toSet()
        val spelt = namesIn(tag.replace(unit, ""))
        val held = namesIn(loose.replace(answer, " "))
        fun isForeign(m: MatchResult): Boolean {
            val name = nameOf(m)
            return elementOf(m) in FORMATTING && m.value !in own &&
                spelt.count { it == name } <= held.count { it == name }
        }
        val (closing, opening) = loose.findAll(answer).filter(::isForeign).partition { it.groupValues[1].isNotEmpty() }
        val off = opening.map(::elementOf) intersect closing.map(::elementOf).toSet()
        if ((opening + closing).any { elementOf(it) !in off }) return null
        val marked = loose.replace(answer) { m -> if (isForeign(m)) REMOVED.toString() else m.value }
        return removed.replace(marked) { m ->
            val space = m.value.replace("$REMOVED", "")
            if ('\n' in space) space else space.take(1)
        }
    }

    private fun elementOf(m: MatchResult) = m.groupValues[2].lowercase()

    private fun nameOf(m: MatchResult) = m.groupValues.drop(1).joinToString("").lowercase()

    // The names [text] spells as a tag, attributes and all, or in brackets
    private fun namesIn(text: String): List<String> {
        val words = Normalizer.normalize(text.replace("$WORD_JOINER", ""), Normalizer.Form.NFKC).lowercase()
        return (loose.findAll(words).map(::nameOf) + bracketed.findAll(words).map { it.groupValues[1] }).toList()
    }

    // Where a tag was taken off, by a noncharacter no text holds, with the space around it
    private const val REMOVED = '\uFDD0'
    private val removed = Regex("[\\s\\p{Z}]*$REMOVED[\\s\\p{Z}$REMOVED]*")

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
