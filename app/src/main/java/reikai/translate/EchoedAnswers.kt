package reikai.translate

import dev.zacsweers.metro.Inject
import reikai.translate.ChapterTranslationService.Companion.sameLanguage
import java.lang.Character.UnicodeScript

/**
 * An answer handed back as its own source, which a model does when it skips a line, told apart from one a correct
 * translation leaves as it was (a name, an English line, a number). An echo is stored as no answer, so the line is
 * asked again. FOSS builds identify no language and so judge by script alone.
 */
@Inject
class EchoedAnswers(private val language: ChapterLanguage) {

    /**
     * [answers], by source text, without the ones that echo their source untranslated from [from] into [to], or the
     * text it was [sentAs] once the glossary's names were swapped in, which an echo hands back.
     */
    suspend fun dropFrom(
        answers: Map<String, String>,
        from: String,
        to: String,
        sentAs: (String) -> String = { it },
    ): Map<String, String> = answers.filterNot { (source, answer) ->
        isEcho(source, answer, from, to) ||
            sentAs(source).let { sent -> sent != source && isScriptEcho(sent, answer, from, to) }
    }

    // The sent text handed back while it still holds letters the target is not written in. By script alone: a unit of
    // names only sends their right spelling, which language identification can misread as another language
    private fun isScriptEcho(sent: String, answer: String, from: String, to: String): Boolean =
        answer.trim() == sent.trim() && !sameLanguage(from, to) &&
            scriptsOf(sent).keys.any { it != UnicodeScript.LATIN && it !in writtenIn(to) }

    suspend fun isEcho(source: String, answer: String, from: String, to: String): Boolean {
        // A rewrite keeps its language, so a line it leaves as it was is its answer
        if (answer.trim() != source.trim() || sameLanguage(from, to)) return false
        val scripts = scriptsOf(source)
        val written = writtenIn(to)
        // Latin passes everywhere: a name or a game term kept in Latin letters is right in any script
        if (scripts.keys.any { it != UnicodeScript.LATIN && it !in written }) return true
        // Too short to identify reliably: ML Kit reads "Mr. Kim" as Arabic in Latin letters
        if (scripts.values.sum() < MIN_IDENTIFIED_LETTERS) return false
        val identified = language.identify(answer) ?: return false
        return !sameLanguage(identified, to)
    }

    // Letters every script shares, the long vowel mark `ー` among them, say nothing of the language: a line of them
    // alone is right left as it was
    private fun scriptsOf(text: String): Map<UnicodeScript, Int> = text.codePoints()
        .filter(Character::isLetter)
        .toArray()
        .groupBy(UnicodeScript::of)
        .filterKeys { it != UnicodeScript.COMMON && it != UnicodeScript.INHERITED }
        .mapValues { it.value.size }

    private fun writtenIn(to: String): Set<UnicodeScript> =
        NON_LATIN_TARGETS[to.substringBefore('-').lowercase()] ?: setOf(UnicodeScript.LATIN)

    private companion object {
        const val MIN_IDENTIFIED_LETTERS = 20

        // The targets the engines offer that are not written in Latin letters; every other one is
        val NON_LATIN_TARGETS = mapOf(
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
}
