package reikai.translate

import java.lang.Character.UnicodeScript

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

    /**
     * Whether [text], from a work in [from], reads in [to] as it is ("Chapter 1" of a Japanese series, into English): all
     * its letters are of [to]'s scripts and [from] is written in none of them, so they are no words of its. Never told of an
     * unknown [from], nor of two languages sharing a script.
     */
    fun readsAlready(text: String, from: String, to: String): Boolean {
        val language = from.substringBefore('-').lowercase()
        if (from == ChapterTranslationService.AUTO || language in ALSO_LATIN) return false
        val target = writtenIn(to)
        return writtenIn(from).none { it in target } && scriptsOf(text).keys.all { it in target }
    }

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

    private val ORIGINALS = mapOf(
        UnicodeScript.HAN to UnicodeScript.HAN,
        UnicodeScript.HANGUL to UnicodeScript.HANGUL,
        UnicodeScript.HIRAGANA to UnicodeScript.KATAKANA,
        UnicodeScript.KATAKANA to UnicodeScript.KATAKANA,
    )

    private fun writtenIn(to: String): Set<UnicodeScript> =
        NON_LATIN_TARGETS[to.substringBefore('-').lowercase()] ?: setOf(UnicodeScript.LATIN)

    // Written in Latin letters too, whatever [writtenIn] says of them as targets
    private val ALSO_LATIN = setOf("sr", "kk", "tt")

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
