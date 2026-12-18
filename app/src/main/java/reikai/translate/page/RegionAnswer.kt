package reikai.translate.page

import reikai.translate.TargetScripts
import reikai.translate.engine.AiEngine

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
            missing(original, answer) || TargetScripts.foreignTo(answer, to) -> UNANSWERED
            else -> ANSWERED
        }

        /** Whether [reply] reads as an answer at all; one that does not is [GARBLED], and never kept for a later run. */
        fun readable(reply: String): Boolean = runCatching { AiEngine.answerObject(reply) }.isSuccess

        /**
         * Whether [answer] gives [original] nothing at all: blank, or the original handed back. Only this keeps a page
         * from being drawn; one still holding a few of the original's letters earns a read again, then is drawn.
         */
        fun missing(original: String, answer: String): Boolean =
            MissedText.hasOriginal(original) && (answer.isBlank() || answer.trim() == original.trim())
    }
}
