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
            TargetScripts.foreignTo(sent, to)

    suspend fun isEcho(source: String, answer: String, from: String, to: String): Boolean {
        // A rewrite keeps its language, so a line it leaves as it was is its answer
        if (answer.trim() != source.trim() || sameLanguage(from, to)) return false
        if (TargetScripts.foreignTo(source, to)) return true
        // Too short to identify reliably: ML Kit reads "Mr. Kim" as Arabic in Latin letters
        if (TargetScripts.scriptsOf(source).values.sum() < MIN_IDENTIFIED_LETTERS) return false
        val identified = language.identify(answer) ?: return false
        return !sameLanguage(identified, to)
    }

    private companion object {
        const val MIN_IDENTIFIED_LETTERS = 20
    }
}
