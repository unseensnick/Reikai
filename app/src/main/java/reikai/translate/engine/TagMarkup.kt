package reikai.translate.engine

import org.jsoup.parser.Parser

/**
 * A unit's numbered tags (`<b1>`) in the markup an engine's own mode keeps, and back. The text between them is
 * escaped going out and unescaped once on the way back, so nothing reaches the kernel entity-escaped.
 */
object TagMarkup {

    /** A numbered tag's name (`b1`), the grammar every reader of the tags shares. */
    const val NAME = "[a-z]+\\d+"

    private val tag = Regex("<(/?)($NAME)>")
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

    private fun escaped(unit: String, tagAs: (MatchResult) -> String): String {
        val out = StringBuilder()
        var from = 0
        for (m in tag.findAll(unit)) {
            out.append(escape(unit.substring(from, m.range.first))).append(tagAs(m))
            from = m.range.last + 1
        }
        return out.append(escape(unit.substring(from))).toString()
    }

    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /** Entities decoded, the kernel's tags kept: a decoded `&lt;b1&gt;` would read as a tag, so it is unescaped piecewise. */
    private fun unescaped(answer: String): String {
        val out = StringBuilder()
        var from = 0
        for (m in tag.findAll(answer)) {
            out.append(Parser.unescapeEntities(answer.substring(from, m.range.first), false)).append(m.value)
            from = m.range.last + 1
        }
        return out.append(Parser.unescapeEntities(answer.substring(from), false)).toString()
    }
}
