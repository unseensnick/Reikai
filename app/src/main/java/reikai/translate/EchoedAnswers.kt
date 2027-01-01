package reikai.translate

import dev.zacsweers.metro.Inject
import reikai.translate.ChapterTranslationService.Companion.sameLanguage
import java.lang.Character.UnicodeScript

/**
 * An answer handed back as its own source ([TargetScripts.isHandedBack]), which a model does when it skips a line, told
 * apart from one a correct translation leaves as it was (a name, an English line, a number). An echo is stored as no
 * answer, so the line is asked again. FOSS builds identify no language and so judge by script alone.
 */
@Inject
class EchoedAnswers(private val language: LanguageDetector) {

    /** [source], of sound marks alone, as it reads in [to] ([SoundMarks]); null for any other, or a rewrite's own. */
    fun marksIn(source: String, from: String, to: String): String? =
        SoundMarks.answerTo(source, to).takeUnless { sameLanguage(from, to) }

    /**
     * [answers], by source text, that answer it: none that echoes it untranslated from [from] into [to], or the text it
     * was [sentAs] once the glossary's names were swapped in, which an echo hands back. Marks answered in marks read as
     * their punctuation.
     */
    suspend fun usable(
        answers: Map<String, String>,
        from: String,
        to: String,
        sentAs: (String) -> String = { it },
    ): Map<String, String> = buildMap {
        answers.forEach { (source, answer) ->
            val marks = marksIn(source, from, to)?.takeIf { SoundMarks.answerTo(answer, to) != null }
            if (marks != null) {
                put(source, marks)
            } else if (!isEcho(source, answer, from, to) && !isSentEcho(source, sentAs(source), answer, from, to)) {
                put(source, answer)
            }
        }
    }

    private fun isSentEcho(source: String, sent: String, answer: String, from: String, to: String) =
        sent != source && isScriptEcho(sent, answer, from, to)

    // The sent text handed back while it still holds letters the target is not written in. By script alone: a unit of
    // names only sends their right spelling, which language identification can misread as another language
    private fun isScriptEcho(sent: String, answer: String, from: String, to: String): Boolean =
        !sameLanguage(from, to) && TargetScripts.foreignTo(sent, to) && TargetScripts.isHandedBack(sent, answer, to)

    suspend fun isEcho(source: String, answer: String, from: String, to: String): Boolean {
        // A rewrite keeps its language, so a line it leaves as it was is its answer
        if (sameLanguage(from, to)) return false
        if (!TargetScripts.isHandedBack(source, answer, to)) return false
        if (TargetScripts.foreignTo(source, to)) return true
        if (!mayEcho(source, to)) return false
        val identified = language.identify(answer) ?: return false
        return !sameLanguage(identified, to)
    }

    companion object {
        /** Whether [text] left as it was may be untranslated: letters [to] is not written in, or enough to identify. */
        fun mayEcho(text: String, to: String): Boolean = TargetScripts.foreignTo(text, to) ||
            TargetScripts.scriptsOf(text).values.sum() >= MIN_IDENTIFIED_LETTERS

        // Fewer are too short to identify reliably: ML Kit reads "Mr. Kim" as Arabic in Latin letters
        private const val MIN_IDENTIFIED_LETTERS = 20
    }
}
