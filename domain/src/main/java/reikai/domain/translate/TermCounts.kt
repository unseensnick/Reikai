package reikai.domain.translate

import java.text.Normalizer

/**
 * How often [original] has each of a group's [terms], those it has none of left out. On a page ([isPage]) a term is met
 * across the spaces and line breaks a balloon puts inside a word, and in any of the widths a recogniser gives a letter.
 */
fun termCounts(original: String, terms: Collection<String>, isPage: Boolean): Map<String, Int> {
    fun String.asRead() =
        if (isPage) Normalizer.normalize(this, Normalizer.Form.NFKC).filterNot(Char::isWhitespace) else this
    val text = original.asRead()
    return terms.distinct().associateWith { term ->
        term.asRead().let { if (it.isEmpty()) 0 else text.split(it).size - 1 }
    }.filterValues { it > 0 }
}
