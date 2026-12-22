package reikai.translate.page

import eu.kanade.tachiyomi.util.lang.Hash
import reikai.translate.ChapterKey
import reikai.translate.PaidRequests
import reikai.translate.TranslationStorage
import reikai.translate.engine.AiEngine
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode

/**
 * The engine's answers to questions about page images, kept in the translation cache as each comes, so a run cut short
 * by a failure or a pause pays only for what it never got an answer to, and asked through [paid], so a question out
 * for another run is waited for rather than paid for twice. [readKey] names what decides an answer beyond the image
 * and the question: the reader's engine and model, and the chapter's epoch, so Translate again asks afresh.
 */
internal class ImageAnswers(
    private val session: TranslationStorage.Session,
    private val readKey: String,
    private val paid: PaidRequests,
    /** The chapter the questions are asked for, which their spend is counted under. */
    private val chapter: ChapterKey?,
    /** Whether the reader's settings are still those [readKey] was read under, without which nothing is kept. */
    private val answeredUnder: () -> Boolean,
    /** Whether a question asked again in one run may go out again ([reikai.translate.engine.Spending.mayAskAgain]). */
    private val mayAskAgain: () -> Boolean,
) {
    // Each question's last answer this run, usable or not, which an engine that charges answers a repeat with
    private val asked = mutableMapOf<String, String?>()

    /** [ask]'s answer as [read] makes it out; one it makes nothing of is neither kept nor replayed, so Retry asks again. */
    suspend fun <T : Any> of(jpeg: ByteArray, prompt: String, read: (String) -> T?, ask: suspend () -> String): T? {
        // The series' names a question lists stay out of its key, so a name learned or edited since never pays again for
        // an answer already given, as a kept page is not read again for one
        val question = prompt.substringBefore(AiEngine.SPELLINGS).substringBefore(AiEngine.NAMES)
        val key = Hash.sha256(listOf(readKey, Hash.sha256(jpeg), question).joinToString("\u0000"))
        // Asked again in this run, a question goes out again to a free engine, since its first answer could not be
        // used; an engine that charges is never paid twice for it, so it gets this run's answer back, read as the first
        // was
        if (key in asked && !mayAskAgain()) {
            return read(asked[key] ?: throw TranslationFailure("The question was not answered", ErrorCode.BAD_ANSWER))
        }
        asked[key] = null
        val answer = try {
            paid.question(
                key,
                cached = { session.get(listOf(key))[key]?.takeIf { read(it) != null } },
                takes = { read(it) != null },
                // Asked as the reader's settings changed, the answer is under other settings, not this key's to keep
                keep = { if (answeredUnder()) session.put(mapOf(key to it)) },
                chapter = chapter,
                ask = ask,
            )
        } catch (e: TranslationFailure) {
            // An answer the engine could not read (cut off at its cap) is one nothing can be read from
            if (e.code != ErrorCode.BAD_ANSWER) throw e
            null
        }
        asked[key] = answer
        return answer?.let(read)
    }
}
