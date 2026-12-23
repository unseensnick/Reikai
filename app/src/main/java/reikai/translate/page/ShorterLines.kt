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
import reikai.util.runCatchingCancellable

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

    /**
     * The lines still to be asked, laid as they are meanwhile, so a page holding one is shown but not done: each with
     * why its request came to nothing, or null where nobody agreed to pay for it (or [SpendGate.keptOnly] asks nothing).
     */
    val missing: Map<String, TranslationFailure?>
        field = mutableMapOf<String, TranslationFailure?>()

    /**
     * Each of [lines] shorter, or null where it is laid as it is: the engine's answer is no shorter, or it is [missing].
     * Throws [Stopped] at a closed gate or once the engine's settings changed; what was answered is kept.
     */
    suspend fun of(lines: List<String>): List<String?> = runCatchingCancellable { shortened(lines) }.getOrElse { e ->
        val why = e as? TranslationFailure ?: TranslationFailure(e.message.orEmpty(), ErrorCode.UNKNOWN)
        lines.forEach { missing[it] = why }
        lines.map { null }
    }

    private suspend fun shortened(lines: List<String>): List<String?> {
        val asks = lines.map {
            Ask(it, Hash.sha256(listOf(SHORTER, engine.cacheKey, PROMPT, to, it).joinToString("\u0000")))
        }
        if (gate.keptOnly) {
            val kept = session.get(asks.map { it.key }, chapter, to)
            asks.filter { it.key !in kept }.forEach { missing[it.text] = null }
            return asks.map { shorterOf(kept[it.key], it.text) }
        }
        val sent = mutableSetOf<String>()
        val asked = withContext(gate) {
            paid.texts(
                engine,
                asks,
                {
                    sent += it
                    TranslationRequest(it, to, to, prompt = PROMPT)
                },
                cached = { asks ->
                    session.get(asks.map { it.key }, chapter, to).let { kept -> asks.associateWithKept(kept) }
                },
                // An answer no shorter is kept too, so the line is not asked again at the next draw
                judge = { _, answer -> answer },
                store = { answers -> session.put(answers.mapKeys { (ask, _) -> ask.key }, chapter, stamp) },
                chapter = chapter.key,
            )
        }
        val why = when (val end = asked.end) {
            is Asked.End.Failed -> TranslationFailure(end.error.message, end.error.code)
            is Asked.End.Stopped -> if (end.notAgreed) null else throw Stopped()
            Asked.End.SettingsChanged -> throw Stopped()
            null -> TranslationFailure("A cramped line was left unanswered", ErrorCode.BAD_ANSWER)
        }
        if (why?.code == ErrorCode.STORAGE_FAILED) unstored = true
        val left = asks.filter { it !in asked.answers }
        val replied = why?.code == ErrorCode.BAD_ANSWER || why?.code == ErrorCode.DECLINED
        val given = if (replied) settled(left.filter { it.text in sent }) else emptySet()
        val cause = if (unstored) {
            TranslationFailure(
                "The answers could not be stored",
                ErrorCode.STORAGE_FAILED,
            )
        } else {
            why
        }
        left.filter { it !in given }.forEach { missing[it.text] = cause }
        return asks.map { shorterOf(asked.answers[it], it.text) }
    }

    // Of [refused], lines the engine was sent and replied to with nothing usable, those it did so to once before: kept as
    // answered no shorter, or an engine that never shortens one would leave its page offering a paid Retry for good
    private suspend fun settled(refused: List<Ask>): Set<Ask> {
        if (refused.isEmpty()) return emptySet()
        val before = session.get(refused.map { REFUSED + it.key }, chapter, to)
        val again = refused.filterTo(mutableSetOf()) { REFUSED + it.key in before }
        try {
            val _ = session.put(
                refused.associate { if (it in again) it.key to it.text else REFUSED + it.key to it.text },
                chapter,
                stamp,
            )
        } catch (_: TranslationFailure) {
            unstored = true
        }
        return again
    }

    private fun List<Ask>.associateWithKept(kept: Map<String, String>) =
        filter { it.key in kept }.associateWith { kept.getValue(it.key) }

    private fun shorterOf(answer: String?, line: String) =
        answer?.trim()?.takeIf { it.isNotEmpty() && it.length < line.trim().length }

    companion object {
        private const val SHORTER = "shorter"

        // Before a line's key in the cache: the engine replied once with no shorter English for it
        private const val REFUSED = "refused:"

        const val PROMPT = "Each string is the lettering of one speech bubble in a comic, already in " +
            "{TARGET_LANG}, too long for its bubble to be read. Shorten each to about half its length or less: keep " +
            "its meaning, its tone and every name, and drop filler words and repetition."
    }
}
