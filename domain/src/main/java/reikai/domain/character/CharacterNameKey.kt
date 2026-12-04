package reikai.domain.character

import java.text.Normalizer
import java.util.Locale

private val WHITESPACE = Regex("\\s+")

private val FOLDED_SCRIPTS = setOf(
    Character.UnicodeScript.LATIN,
    Character.UnicodeScript.GREEK,
    Character.UnicodeScript.CYRILLIC,
)

/**
 * The form two character names are compared in, by search and by [carrySheet]. Accents fold only after a
 * Latin, Greek or Cyrillic letter: elsewhere a mark is part of the letter (バ and ハ, a Thai tone), so it is
 * kept, which is why this does not reuse foldDiacritics. Punctuation is kept too.
 */
fun characterNameKey(name: String): String {
    val compatible = Normalizer.normalize(name, Normalizer.Form.NFKC)
        .trim()
        .replace(WHITESPACE, " ")
        .lowercase(Locale.ROOT)
    val decomposed = Normalizer.normalize(compatible, Normalizer.Form.NFD)
    val kept = StringBuilder(decomposed.length)
    var baseScript: Character.UnicodeScript? = null
    var index = 0
    while (index < decomposed.length) {
        val codePoint = decomposed.codePointAt(index)
        if (Character.getType(codePoint) == Character.NON_SPACING_MARK.toInt()) {
            if (baseScript !in FOLDED_SCRIPTS) kept.appendCodePoint(codePoint)
        } else {
            baseScript = Character.UnicodeScript.of(codePoint)
            kept.appendCodePoint(codePoint)
        }
        index += Character.charCount(codePoint)
    }
    return Normalizer.normalize(kept, Normalizer.Form.NFC)
}

/** The sheet's list, by name key then id, keeping each character whose name or other name holds [query]. */
fun CharacterSheet.listed(query: String): List<SheetCharacter> {
    val wanted = characterNameKey(query)
    return characters
        .map { it to characterNameKey(it.name) }
        .filter { (character, key) ->
            wanted.isEmpty() || key.contains(wanted) ||
                character.aliases.lineSequence().any { characterNameKey(it).contains(wanted) }
        }
        .sortedWith(compareBy({ it.second }, { it.first.id }))
        .map { it.first }
}
