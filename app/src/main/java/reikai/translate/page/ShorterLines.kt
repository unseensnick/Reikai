package reikai.translate.page

import eu.kanade.tachiyomi.util.lang.Hash
import kotlinx.coroutines.withContext
import reikai.translate.Ask
import reikai.translate.Asked
import reikai.translate.PaidRequests
import reikai.translate.SpendGate
import reikai.translate.Stopped
import reikai.translate.TranslatedChapter
import reikai.translate.TranslationStorage
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult.ErrorCode

/**
 * Shorter English for the lines the lettering found cramped, asked of [engine], one that takes a prompt, through
 * [paid] and [gate], English to English as a rewrite. Each answer is kept in the session's cache as it lands, so a page
 * drawn again finds the same lines cramped and asks nothing again, and a line out for another page is waited for.
 */
internal class ShorterLines(
    private val engine: TranslationEngine,
    private val to: String,
    private val session: TranslationStorage.Session,
    private val gate: SpendGate,
    private val paid: PaidRequests,
    /** The chapter the lines are kept for, so Delete translation finds them, and its spend counted under. */
    private val chapter: TranslatedChapter,
    /** The stamp its run was planned at: a line answered after Translate again or Delete translation is not kept. */
    private val stamp: Long,
) {
    /** Whether an answer could be kept nowhere, as the phone is full: it is used, and nothing more is to be asked. */
    var unstored = false
        private set

    /** Whether a line went unasked for that, laid as it is meanwhile. */
    var missed = false
        private set

    /** A tile with a [REFUSED] line: its page waits for Translate rather than be kept cramped. */
    class KeptOnly : Exception("Shorter lines are asked only once agreed")

    /**
     * Each of [lines] shorter, or null where the engine's answer is no shorter, [REFUSED] where nobody agreed to pay for
     * one (or [SpendGate.keptOnly] asks nothing), or [UNANSWERED] where the engine left it out ([forPage]). Throws
     * [TranslationFailure] where it failed, so the pages holding the lines are drawn again rather than kept without
     * them, and [Stopped] at a closed gate or once the engine's settings changed; what was answered is kept.
     */
    suspend fun of(lines: List<String>): List<String?> {
        val asks = lines.map {
            Ask(it, Hash.sha256(listOf(SHORTER, engine.cacheKey, PROMPT, to, it).joinToString("\u0000")))
        }
        // Only the tiles holding such a line wait for Translate; the rest of the batch draws from what is kept
        if (gate.keptOnly) {
            val kept = session.get(asks.map { it.key }, chapter, to)
            return asks.map { if (it.key in kept) shorterOf(kept[it.key], it.text) else REFUSED }
        }
        val asked = withContext(gate) {
            paid.texts(
                engine,
                asks,
                { TranslationRequest(it, to, to, prompt = PROMPT) },
                cached = { asks ->
                    session.get(asks.map { it.key }, chapter, to).let { kept -> asks.associateWithKept(kept) }
                },
                // An answer no shorter is kept too, so the line is not asked again at the next draw
                judge = { _, answer -> answer },
                store = { answers -> session.put(answers.mapKeys { (ask, _) -> ask.key }, chapter, stamp) },
                chapter = chapter.key,
            )
        }
        val missing = when (val end = asked.end) {
            is Asked.End.Failed if end.error.code == ErrorCode.STORAGE_FAILED -> {
                unstored = true
                missed = asks.any { it !in asked.answers }
                null
            }
            is Asked.End.Failed -> throw TranslationFailure(end.error.message, end.error.code)
            is Asked.End.Stopped -> if (end.notAgreed) REFUSED else throw Stopped()
            Asked.End.SettingsChanged -> throw Stopped()
            // A line the engine left out is no answer that the line was short enough: its pages are drawn again
            null -> UNANSWERED
        }
        return asks.map { ask -> if (ask in asked.answers) shorterOf(asked.answers[ask], ask.text) else missing }
    }

    private fun List<Ask>.associateWithKept(kept: Map<String, String>) =
        filter { it.key in kept }.associateWith { kept.getValue(it.key) }

    private fun shorterOf(answer: String?, line: String) =
        answer?.trim()?.takeIf { it.isNotEmpty() && it.length < line.trim().length }

    companion object {
        private const val SHORTER = "shorter"

        /** A line with no shorter English kept, under [SpendGate.keptOnly]: its tile fails as [KeptOnly]. */
        const val REFUSED = "\u0000refused"

        /** A line the engine's answer left out: its tile fails, so its page is drawn again rather than kept cramped. */
        const val UNANSWERED = "\u0000unanswered"

        /**
         * The shorter English for a page's own cramped [own] lines out of a draw's [shorter]: only a page owning a line
         * marked [REFUSED] (it waits for Translate) or [UNANSWERED] (it is drawn again) fails, not the draw's others.
         */
        fun forPage(own: List<String>, shorter: Map<String, String>): Map<String, String> {
            if (own.any { shorter[it] == REFUSED }) throw KeptOnly()
            if (own.any { shorter[it] == UNANSWERED }) {
                throw TranslationFailure("A cramped line was left unanswered", ErrorCode.BAD_ANSWER)
            }
            return shorter.filterKeys { it in own }
        }

        const val PROMPT = "Each string is the lettering of one speech bubble in a comic, already in " +
            "{TARGET_LANG}, too long for its bubble to be read. Shorten each to about half its length or less: keep " +
            "its meaning, its tone and every name, and drop filler words and repetition."
    }
}
