package reikai.domain.translate

import java.text.Normalizer

/**
 * How often an [original] has each of a group's terms, which bounds how often its translation can have their spellings. On
 * a page ([isPage]) a term is met across the spaces and line breaks a balloon puts inside a word.
 */
class TermCounts(original: String, private val isPage: Boolean) {
    private val text = if (isPage) original.compatible() else original
    private val at = text.indices.filter { !isPage || !text[it].isWhitespace() }
    private val read = String(CharArray(at.size) { text[at[it]] })

    /**
     * The count of each of [terms] that is there. In a [spaced] target a spelling is matched at word edges, so every
     * place counts; elsewhere it is met inside other words, so only a place where the term stands alone does: outside a
     * longer one of [terms], a longer run of katakana or a longer alphabetic word.
     */
    fun of(terms: Collection<String>, spaced: Boolean): Map<String, Int> {
        val taken = BooleanArray(read.length)
        return terms.distinct().sortedByDescending { it.length }.associateWith { term ->
            val places = placesOf(term)
            if (spaced) return@associateWith places.size
            val free = places.filter { place -> place.none { taken[it] } }
            free.forEach { place -> place.forEach { taken[it] = true } }
            free.count { !isInWord(it) }
        }.filterValues { it > 0 }
    }

    private fun placesOf(term: String): List<IntRange> {
        val own = if (isPage) term.compatible().filterNot(Char::isWhitespace) else term
        if (own.isEmpty()) return emptyList()
        return generateSequence(read.indexOf(own)) { read.indexOf(own, it + own.length) }
            .takeWhile { it >= 0 }.map { it until it + own.length }.toList()
    }

    private fun isInWord(place: IntRange): Boolean {
        val (start, end) = at[place.first] to at[place.last]
        return isOneWord(text[start], text.getOrNull(start - 1)) || isOneWord(text[end], text.getOrNull(end + 1))
    }

    private fun isOneWord(edge: Char, beside: Char?) =
        beside != null && ((edge.isKatakana() && beside.isKatakana()) || (edge.isAlphabetic() && beside.isAlphabetic()))

    // As a page's readings are compared: its recognisers give a letter in more than one width
    private fun String.compatible() = Normalizer.normalize(this, Normalizer.Form.NFKC)

    private fun Char.isKatakana() = this in 'ァ'..'ヺ' || this == 'ー'
}

/** Whether this is a letter of a script whose words are told by the letters round them, with nothing attached to one. */
internal fun Char.isAlphabetic() = isLetter() && Character.UnicodeScript.of(code) !in ATTACHING

// Written without spaces between words, or with particles and titles on the word itself
private val ATTACHING = setOf(
    Character.UnicodeScript.HAN,
    Character.UnicodeScript.HIRAGANA,
    Character.UnicodeScript.KATAKANA,
    Character.UnicodeScript.HANGUL,
    Character.UnicodeScript.THAI,
    Character.UnicodeScript.LAO,
    Character.UnicodeScript.KHMER,
    Character.UnicodeScript.MYANMAR,
)
