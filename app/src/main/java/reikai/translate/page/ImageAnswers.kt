package reikai.translate.page

import eu.kanade.tachiyomi.util.lang.Hash
import reikai.translate.TranslationStorage
import reikai.translate.engine.AiEngine
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode

/**
 * The engine's answers to questions about page images, kept in the translation cache as each comes, so a run cut short
 * by a failure or a pause pays only for what it never got an answer to. [readKey] names what decides an answer beyond
 * the image and the question: the reader's engine and model, and the chapter's epoch, so Translate again asks afresh.
 */
internal class ImageAnswers(
    private val session: TranslationStorage.Session,
    private val readKey: String,
    /** Whether the reader's settings are still those [readKey] was read under, without which nothing is kept. */
    private val answeredUnder: () -> Boolean,
    /** Whether a question asked again in one run may go out again ([reikai.translate.engine.Spending.mayAskAgain]). */
    private val mayAskAgain: () -> Boolean,
) {
    // Each question's last answer this run, usable or not, which an engine that charges answers a repeat with
    private val asked = mutableMapOf<String, String?>()

    /** An answer [usable] refuses is neither kept nor replayed, so Retry asks that question again. */
    suspend fun of(jpeg: ByteArray, prompt: String, usable: (String) -> Boolean, ask: suspend () -> String): String {
        // The series' names a question lists stay out of its key, so a name learned or edited since never pays again for
        // an answer already given, as a kept page is not read again for one
        val question = prompt.substringBefore(AiEngine.SPELLINGS).substringBefore(AiEngine.NAMES)
        val key = Hash.sha256(listOf(readKey, Hash.sha256(jpeg), question).joinToString("\u0000"))
        // Asked again in this run, a question goes out again to a free engine, since its first answer could not be
        // used; an engine that charges is never paid twice for it, so it gets this run's answer back, which the caller
        // judges as it judged the first
        val first = key !in asked
        if (!first && !mayAskAgain()) {
            return asked[key] ?: throw TranslationFailure("The question was not answered", ErrorCode.BAD_ANSWER)
        }
        if (first) session.get(listOf(key))[key]?.takeIf(usable)?.let { return it.also { asked[key] = it } }
        asked[key] = null
        return ask().also {
            asked[key] = it
            // Asked as the reader's settings changed, the answer is under other settings, not this key's to keep
            if (usable(it) && answeredUnder()) session.put(mapOf(key to it))
        }
    }
}
