package reikai.domain.novel

import reikai.domain.chapter.editDistance
import java.lang.Character.UnicodeScript

/**
 * A chapter [name]'s title, to tell whether another name carries it spelled, cut or annotated differently. Close
 * titles of different chapters pass too ("The Guard" and "The Guards"), so it is only asked of two chapters the rest
 * of the list already puts at one place, and is never a key of its own (docs/dev/subsystems/merged-series.md).
 */
internal class NovelTitleSpelling(name: String) {

    private val title = titleOf(name)
    private val closedUp = closedUp(title)
    private val words = title.split(' ')

    /** The title without the release note the name ends in ("(Edited!)"), or null when it has none. */
    private val closedUpBare = note.find(name)
        ?.takeUnless { found -> word.findAll(found.groupValues[1].lowercase()).any { tellsApart(it.value) } }
        ?.let { closedUp(titleOf(name.substring(0, it.range.first))) }

    fun isOneWith(other: NovelTitleSpelling): Boolean {
        if (title.isEmpty() || other.title.isEmpty()) return false
        return closedUp == other.closedUp || isMisspelled(words, other.words) ||
            closedUpBare == other.closedUp || closedUp == other.closedUpBare
    }

    private companion object {
        const val SHORTEST_MISSPELLED = 5
        const val SHORTEST_REPLACED = 7

        fun titleOf(name: String): String =
            NovelChapterAggregation.normalizedTitle(withCapitalI(withLatinLetters(NovelChapterAggregation.elide(name))))

        /** One word differs, by one letter or two swapped ones, and neither says which chapter of several this is. */
        fun isMisspelled(a: List<String>, b: List<String>): Boolean {
            if (a.size != b.size) return false
            val at = a.indices.singleOrNull { a[it] != b[it] } ?: return false
            val (short, long) = listOf(a[at], b[at]).sortedBy { it.length }
            if (tellsApart(short) || tellsApart(long)) return false
            // Some sites cut the last letter of a title, however short its last word is.
            if (at == a.lastIndex && short.length > 1 && long.dropLast(1) == short) return true
            return when {
                short.length < SHORTEST_MISSPELLED -> false
                isSwapped(short, long) -> true
                // "Night" and "Light" are two words, not one misspelled.
                short.length == long.length && short.length < SHORTEST_REPLACED -> false
                else -> editDistance(short, long) == 1
            }
        }

        fun isSwapped(a: String, b: String): Boolean {
            if (a.length != b.length) return false
            val at = a.indices.firstOrNull { a[it] != b[it] } ?: return false
            return at < a.lastIndex && a[at] == b[at + 1] && a[at + 1] == b[at] && a.drop(at + 2) == b.drop(at + 2)
        }

        val romanNumeral = Regex("""(?=.)m{0,3}(?:cm|cd|d?c{0,3})(?:xc|xl|l?x{0,3})(?:ix|iv|v?i{0,3})""")

        // A letter there is a word or a syllable, and a number is written with them, so one that differs is no typo.
        val eastAsian = setOf(UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HANGUL)
        val orderWords = (
            "one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen " +
                "seventeen eighteen nineteen twenty thirty forty fifty sixty seventy eighty ninety hundred thousand " +
                "million first second third fourth fifth sixth seventh eighth ninth tenth eleventh twelfth " +
                "half start begin beginning middle end ending final last previous next upper lower before after " +
                "early late old new"
            ).split(' ').toSet()

        /** A word one title of a series differs from the next by. */
        fun tellsApart(word: String) = word.any { it.isDigit() } || word in orderWords ||
            romanNumeral.matches(word) || word.any { UnicodeScript.of(it.code) in eastAsian }

        val word = Regex("""[\p{L}\p{N}]+""")

        /** Only a note on the release goes: "(Continued)", "(Aftermath)" or "(B)" may be all that names the chapter. */
        val note = Regex(
            """\s*[(\[]\s*((?:please\s+)?(?:edited|refresh|vote|cast your|requesting|correct title|double chapter)""" +
                """\b[^()\[\]]*)[)\]]\s*$""",
            RegexOption.IGNORE_CASE,
        )

        // Two numbers stay two: "Level 1 1" is not "Level 11".
        val spaceInWords = Regex("""(?<![0-9]) | (?![0-9])""")

        fun closedUp(title: String) = title.replace(spaceInWords, "")

        // By shape, so case matters: the Cyrillic capital "В" looks like B and the small "в" like nothing.
        val latinDouble = (
            "АВЕЅІЈКМНОРСТХУҮԚԜ".zip("ABESIJKMHOPCTXYYQW") + "аеѕіјорсухԁһԛԝӏ".zip("aesijopcyxdhqwl") +
                "ΑΒΕΖΗΙΚΜΝΟΡΤΥΧ".zip("ABEZHIKMNOPTYX") + "ονι".zip("ovi")
            ).toMap()

        /** Cyrillic and Greek letters some sites put into English words, back in Latin. */
        fun withLatinLetters(name: String): String = name.map { latinDouble[it] ?: it }.joinToString("")

        val romanWithL = Regex("""[lLIVX]+""")
        val lBeforeConsonant = Regex("""^(?:l(?=[bcdfgkmnprstwxz])|L(?=n$|[bcdfgkmnprstwxz]\p{L}{2}))""")
        val capitalIInWord = Regex("""(?<=[a-z])I""")

        /** An l where no word or numeral has one, as the capital I it was copied from ("lsland", "World War ll"), and
         *  the reverse inside a word. "Fail" and "Fall" are both words, so nothing decides between them. */
        fun withCapitalI(name: String): String = word.replace(name) { match ->
            val token = match.value
            when {
                !romanWithL.matches(token) -> token.replace(lBeforeConsonant, "I").replace(capitalIInWord, "l")
                // "XL" is forty, not a misread "XI".
                romanNumeral.matches(token.lowercase()) -> token
                else -> token.replace('l', 'I').replace('L', 'I')
            }
        }
    }
}
