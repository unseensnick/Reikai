package reikai.translate

import java.lang.Character.UnicodeScript
import java.text.Normalizer

/**
 * Which scripts a target language is written in, so an answer can be told to still hold its source's letters, and
 * which letters are an original script's: the rules the novel echo check and every page read share.
 */
object TargetScripts {

    /** Whether [text] holds letters of a script other than Latin that [to] is not written in. */
    fun foreignTo(text: String, to: String): Boolean {
        val written = writtenIn(to)
        // Latin passes everywhere: a name or a game term kept in Latin letters is right in any script
        return scriptsOf(text).keys.any { it != UnicodeScript.LATIN && it !in written }
    }

    /** Whether [text] holds a letter of a script [language] is written in. */
    fun isWrittenIn(text: String, language: String) = scriptsOf(text).keys.any { it in writtenIn(language) }

    // Letters every script shares, the long vowel mark `ー` among them, say nothing of the language: a line of them
    // alone is right left as it was
    fun scriptsOf(text: String): Map<UnicodeScript, Int> = text.codePoints()
        .filter(Character::isLetter)
        .toArray()
        .groupBy(UnicodeScript::of)
        .filterKeys { it != UnicodeScript.COMMON && it != UnicodeScript.INHERITED }
        .mapValues { it.value.size }

    /**
     * The original scripts [text] holds, the ones a page is read and lettered over, by the letters [scriptsOf] counts:
     * Han, Hangul, and kana as [UnicodeScript.KATAKANA], hiragana and katakana being one language's.
     */
    fun originalsOf(text: String): Set<UnicodeScript> = scriptsOf(text).keys.mapNotNullTo(HashSet(), ORIGINALS::get)

    /** Whether [text] holds an original script a page in [scripts] writes: Han always, as ja, zh and ko all write it. */
    fun isWrittenOn(text: String, scripts: Set<UnicodeScript>) =
        originalsOf(text).any { it == UnicodeScript.HAN || it in scripts }

    /**
     * Whether [other] is [text] but for width, spaces and how its Han characters are written, as a model may write a
     * Japanese or traditional line in simplified ones. Which character is which other's is not told, so any Han may
     * stand for any, but no number for another.
     */
    fun isRespelled(text: String, other: String): Boolean {
        val here = charactersOf(text)
        val there = charactersOf(other)
        return here.size == there.size && here.indices.all { isRespelled(here[it], there[it]) }
    }

    // Not chars, as a rarer Han character is two
    private fun charactersOf(text: String): List<Int> = plain(text).codePoints().toArray().toList()

    private fun isRespelled(one: Int, other: Int) = one == other || (isHanWord(one) && isHanWord(other))

    /**
     * Whether [answer] is [text] handed back rather than translated into [to]: as it was or, where [to] is not written
     * in Han, [respelled][isRespelled]. Into Chinese a title may rightly change its Han alone (黒の剣士 to 黑の剑士).
     */
    fun isHandedBack(text: String, answer: String, to: String) = answer.trim() == text.trim() ||
        (UnicodeScript.HAN !in writtenIn(to) && isRespelled(text, answer))

    /**
     * Whether [other] is [text] with a part miswritten: at least half of it the very same at its two ends, which may be
     * respelled between, and its numbers the same. Two names of one list may be this near, so it tells them apart only
     * where there is no other.
     */
    fun isMiswritten(text: String, other: String): Boolean {
        val here = charactersOf(text)
        val there = charactersOf(other)
        val start = here.zip(there).takeWhile { (one, other) -> isRespelled(one, other) }
        val end = here.drop(start.size).reversed().zip(there.drop(start.size).reversed())
            .takeWhile { (one, other) -> isRespelled(one, other) }
        val same = (start + end).count { (one, other) -> one == other }
        return same * 2 >= maxOf(here.size, there.size) && numbersOf(text) == numbersOf(other)
    }

    private fun numbersOf(text: String) = plain(text).filter { it.isDigit() || it in HAN_NUMBERS }

    /** [text] without its spaces, each character in its usual width. */
    fun plain(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC).filterNot(Char::isWhitespace)

    private fun isHanWord(character: Int) =
        UnicodeScript.of(character) == UnicodeScript.HAN && character.toChar() !in HAN_NUMBERS

    private const val HAN_NUMBERS = "〇零一二三四五六七八九十百千万萬億亿两兩壱弐参廿卅"

    private val ORIGINALS = mapOf(
        UnicodeScript.HAN to UnicodeScript.HAN,
        UnicodeScript.HANGUL to UnicodeScript.HANGUL,
        UnicodeScript.HIRAGANA to UnicodeScript.KATAKANA,
        UnicodeScript.KATAKANA to UnicodeScript.KATAKANA,
    )

    private fun writtenIn(to: String): Set<UnicodeScript> =
        NON_LATIN_TARGETS[to.substringBefore('-').lowercase()] ?: setOf(UnicodeScript.LATIN)

    // The targets the engines offer that are not written in Latin letters; every other one is
    private val NON_LATIN_TARGETS = mapOf(
        "ja" to setOf(UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA),
        "zh" to setOf(UnicodeScript.HAN),
        "ko" to setOf(UnicodeScript.HANGUL, UnicodeScript.HAN),
        "ar" to setOf(UnicodeScript.ARABIC),
        "fa" to setOf(UnicodeScript.ARABIC),
        "ur" to setOf(UnicodeScript.ARABIC),
        "he" to setOf(UnicodeScript.HEBREW),
        "iw" to setOf(UnicodeScript.HEBREW),
        "el" to setOf(UnicodeScript.GREEK),
        "th" to setOf(UnicodeScript.THAI),
        "hi" to setOf(UnicodeScript.DEVANAGARI),
        "mr" to setOf(UnicodeScript.DEVANAGARI),
        "ne" to setOf(UnicodeScript.DEVANAGARI),
        "bn" to setOf(UnicodeScript.BENGALI),
        "gu" to setOf(UnicodeScript.GUJARATI),
        "ta" to setOf(UnicodeScript.TAMIL),
        "te" to setOf(UnicodeScript.TELUGU),
        "kn" to setOf(UnicodeScript.KANNADA),
        "ka" to setOf(UnicodeScript.GEORGIAN),
        "hy" to setOf(UnicodeScript.ARMENIAN),
        "am" to setOf(UnicodeScript.ETHIOPIC),
        "ti" to setOf(UnicodeScript.ETHIOPIC),
        "pa" to setOf(UnicodeScript.GURMUKHI),
        "ml" to setOf(UnicodeScript.MALAYALAM),
        "or" to setOf(UnicodeScript.ORIYA),
        "si" to setOf(UnicodeScript.SINHALA),
        "my" to setOf(UnicodeScript.MYANMAR),
        "km" to setOf(UnicodeScript.KHMER),
        "lo" to setOf(UnicodeScript.LAO),
        "bo" to setOf(UnicodeScript.TIBETAN),
        "dz" to setOf(UnicodeScript.TIBETAN),
        "dv" to setOf(UnicodeScript.THAANA),
        "yi" to setOf(UnicodeScript.HEBREW),
        "iu" to setOf(UnicodeScript.CANADIAN_ABORIGINAL),
        "as" to setOf(UnicodeScript.BENGALI),
        "sa" to setOf(UnicodeScript.DEVANAGARI),
    ) + listOf("ps", "ug", "sd", "ks").associateWith { setOf(UnicodeScript.ARABIC) } +
        listOf("ru", "uk", "be", "bg", "mk", "sr", "kk", "mn", "ky", "tg", "tt", "ba", "cv", "ce", "os", "ab", "av")
            .associateWith { setOf(UnicodeScript.CYRILLIC) }
}
