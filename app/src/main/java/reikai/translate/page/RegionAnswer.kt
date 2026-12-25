package reikai.translate.page

import reikai.translate.TargetScripts
import reikai.translate.engine.AiContract
import reikai.translate.engine.stringOrNull

/** What a page region's answer is worth: the one judgement every read of a page makes, numbered, checked or alone. */
enum class RegionAnswer {
    ANSWERED,

    /** The region holds no original text, so there is nothing to answer. */
    NO_TEXT,

    /** Answered blank, handed back as its own words, or still holding letters [to] is not written in. */
    UNANSWERED,

    /** The reply could not be read at all. */
    GARBLED,
    ;

    companion object {
        /** [answer] to a region reading [original], translated into [to]; null when the reply could not be read. */
        fun judge(original: String, answer: String?, to: String): RegionAnswer = when {
            !MissedText.hasOriginal(original) -> NO_TEXT
            answer == null -> GARBLED
            missing(original, answer, to) || TargetScripts.foreignTo(answer, to) -> UNANSWERED
            else -> ANSWERED
        }

        /**
         * Whether [answer] gives [original] nothing at all: blank, or the original handed back in letters [to] is not
         * written in. A Han name handed back on a Chinese or Japanese page is right as it is, as the novel echo check
         * judges it. Only this keeps a page from being drawn; one still holding a few of the original's letters earns a
         * read again, then is drawn.
         */
        fun missing(original: String, answer: String, to: String): Boolean = MissedText.hasOriginal(original) &&
            (answer.isBlank() || (answer.trim() == original.trim() && TargetScripts.foreignTo(original, to)))
    }
}

/** An original and its translation [RegionAnswer.judge] found [RegionAnswer.ANSWERED]: the only text a region takes. */
class AcceptedAnswer private constructor(val original: String, val translation: String) {
    companion object {
        fun of(original: String, translation: String, to: String): AcceptedAnswer? =
            AcceptedAnswer(original, translation)
                .takeIf { RegionAnswer.judge(original, translation, to) == RegionAnswer.ANSWERED }
    }
}

/** [this] region with [answer]'s original and translation. */
fun PageRegion.answeredBy(answer: AcceptedAnswer) =
    copy(original = answer.original, lettering = answer.translation, foundEmpty = false)

/**
 * A reply to a question about one region, read the one way every such reply is: a JSON object whose original and
 * "translation" count only as JSON strings (a JSON null is no answer, never the word "null"), judged into the target.
 */
class RegionReply private constructor(
    val original: String,
    val verdict: RegionAnswer,
    val accepted: AcceptedAnswer?,
    /**
     * Whether the original and the translation were both answered, and blank: the reply that says the region holds no
     * text, where one that leaves either out, or answers in Latin letters, is [RegionAnswer.NO_TEXT] too.
     */
    val isBlank: Boolean,
) {
    companion object {
        /** [reply] read, null where it holds no object (garbled); [cleaned] tidies the original before it is judged. */
        fun of(reply: String, to: String, originalKey: String = "text", cleaned: (String) -> String = String::trim) =
            AiContract.answerObjectOrNull(reply)?.let { answer ->
                val written = listOf(originalKey, "translation").map { answer[it]?.stringOrNull() }
                val original = cleaned(written[0].orEmpty())
                val translation = written[1].orEmpty().trim()
                RegionReply(
                    original,
                    RegionAnswer.judge(original, translation, to),
                    AcceptedAnswer.of(original, translation, to),
                    isBlank = written.all { it?.isBlank() == true },
                )
            }
    }
}
