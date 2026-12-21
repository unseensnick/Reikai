package reikai.translate.page

import eu.kanade.tachiyomi.util.lang.Hash
import kotlinx.coroutines.withContext
import reikai.translate.SpendGate
import reikai.translate.Stopped
import reikai.translate.TranslationStorage
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.translate.engine.TranslationResult.ErrorCode

/**
 * Shorter English for the lines the lettering found cramped, asked of [engine], one that takes a prompt, in one request
 * through [gate], English to English as a rewrite. Each answer is kept in the session's cache, so a page drawn again
 * finds the same lines cramped and asks nothing again.
 */
internal class ShorterLines(
    private val engine: TranslationEngine,
    private val to: String,
    private val session: TranslationStorage.Session,
    private val gate: SpendGate,
) {
    /** A tile with a [REFUSED] line: its page waits for Translate rather than be kept cramped. */
    class KeptOnly : Exception("Shorter lines are asked only once agreed")

    /**
     * Each of [lines] shorter, or null where the engine's answer is no shorter or nobody agreed to pay it, or [REFUSED]
     * where none is kept under [SpendGate.keptOnly], which asks nothing. Throws [TranslationFailure] where it failed, so
     * the pages holding the lines are drawn again rather than kept without them, and [Stopped] at a closed gate.
     */
    suspend fun of(lines: List<String>): List<String?> {
        val keys = lines.map { Hash.sha256(listOf(SHORTER, engine.cacheKey, PROMPT, to, it).joinToString("\u0000")) }
        val kept = session.get(keys)
        val asking = lines.indices.filter { keys[it] !in kept }
        // Only the tiles holding such a line wait for Translate; the rest of the batch draws from what is kept
        if (gate.keptOnly) {
            return lines.indices.map { i ->
                if (i in
                    asking
                ) {
                    REFUSED
                } else {
                    shorterOf(kept[keys[i]], lines[i])
                }
            }
        }
        val answers = asked(asking.map { lines[it] })
        // An answer no shorter is kept too, so the line is not asked again at the next draw
        val answered = asking.indices.mapNotNull { k -> answers.getOrNull(k)?.let { keys[asking[k]] to it } }.toMap()
        if (answered.isNotEmpty()) session.put(answered)
        return lines.indices.map { i -> shorterOf(kept[keys[i]] ?: answered[keys[i]], lines[i]) }
    }

    private fun shorterOf(answer: String?, line: String) =
        answer?.trim()?.takeIf { it.isNotEmpty() && it.length < line.trim().length }

    // One answer per text, or none at all where nobody agreed to pay the engine
    private suspend fun asked(texts: List<String>): List<String?> {
        if (texts.isEmpty()) return emptyList()
        val result = try {
            gate.check(engine)
            withContext(gate) { engine.translate(TranslationRequest(texts, to, to, prompt = PROMPT)) }
        } catch (e: Stopped) {
            if (e.notAgreed) return emptyList()
            throw e
        }
        val answers = when (result) {
            is TranslationResult.Success -> result.texts
            is TranslationResult.Partial -> result.texts.takeIf { it.none { t -> t == null } }
            is TranslationResult.Error -> throw TranslationFailure(result.message, result.code)
        }
        return answers?.takeIf { it.size == texts.size }
            ?: throw TranslationFailure("The lines were not all answered", ErrorCode.BAD_ANSWER)
    }

    companion object {
        private const val SHORTER = "shorter"

        /** A line with no shorter English kept, under [SpendGate.keptOnly]: its tile fails as [KeptOnly]. */
        const val REFUSED = "\u0000refused"

        const val PROMPT = "Each string is the lettering of one speech bubble in a comic, already in " +
            "{TARGET_LANG}, too long for its bubble to be read. Shorten each to about half its length or less: keep " +
            "its meaning, its tone and every name, and drop filler words and repetition."
    }
}
