package reikai.translate.page

import eu.kanade.tachiyomi.util.lang.Hash
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import reikai.translate.PaidRequests
import reikai.translate.TranslatedChapter
import reikai.translate.TranslationRun
import reikai.translate.TranslationStorage
import reikai.translate.Unusable
import reikai.translate.engine.AiContract
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode

/**
 * The engine's answers to questions about page images, kept in the translation cache as each comes, so a run cut short
 * by a failure or a pause pays only for what it never got an answer to, and asked through [paid], so a question out
 * for another run is waited for rather than paid for twice. [readKey] names what decides an answer beyond the image
 * and the question: the reader's engine and model. Kept as [chapter]'s, so Delete translation finds them
 * (Translate again asks them anew), and only while its run, planned at [stamp], is current; [chapter] is also what their spend is counted under.
 */
internal class ImageAnswers(
    private val session: TranslationStorage.Session,
    private val chapter: TranslatedChapter,
    /** The language the run translates into, which a chapter given Translate again is marked in. */
    private val to: String,
    private val stamp: Long,
    private val readKey: String,
    /** [readKey] as answers were kept before keys were made from what is sent, null for none. */
    private val legacyReadKey: String?,
    private val paid: PaidRequests,
    /** Whether the reader's settings are still those [readKey] was read under, without which nothing is kept. */
    private val answeredUnder: () -> Boolean,
    /** Told as an answer could be kept nowhere, since a read nobody wants any more ends with no result to say so. */
    private val notKept: () -> Unit = {},
    /**
     * What each question came to last this run, usable or not, by its key, which an engine that charges answers a repeat
     * with: the run's own, handed to each of its batches, as two can ask about one strip's band.
     */
    private val asked: MutableMap<String, Came> = mutableMapOf(),
    /** Whether a question asked again in one run may go out again ([reikai.translate.engine.Spending.mayAskAgain]). */
    private val mayAskAgain: () -> Boolean,
) {
    /** What a question came to: its [reply], else the [failure] to say why where the engine did answer. */
    class Came(val reply: String? = null, val failure: TranslationFailure? = null)

    // What ends every later question: a refusal they would meet too, or an answer nothing could keep
    private var ended: TranslationFailure? = null

    /** The chapter its questions are asked for, which a tap remembers them by: a page's own image is in the key. */
    val place = session.placeOf(chapter)

    /** Whether an answer could be kept nowhere, as the phone is full: it is used, and nothing more is asked. */
    var unstored = false
        private set

    /**
     * [ask]'s answer, asked by the key it is kept under, as [read] makes it out; one it makes nothing of is neither
     * kept nor replayed, so Retry asks again. [spent] is [PaidRequests.question]'s, told the same key.
     */
    suspend fun <T : Any> of(
        jpeg: ByteArray,
        prompt: String,
        read: (String) -> T?,
        spent: (String) -> Unusable? = { null },
        ask: suspend (String) -> String,
    ): T? {
        val question = questionOf(prompt)
        val key = keyOf(readKey, jpeg, question)
        // Asked again in this run, a question goes out again to a free engine, since its first answer could not be
        // used; an engine that charges is never paid twice for it, so it gets this run's answer back, read as the first
        // was
        if (key in asked && !mayAskAgain()) {
            val last = asked.getValue(key)
            val reply = last.reply ?: throw last.failure ?: unread()
            // Kept now that its asker takes it, where its first reading did not
            return read(reply)?.also {
                if (answeredUnder()) withContext(NonCancellable) { val _ = put(key, reply) }
            }
        }
        asked[key] = Came()
        val answer = try {
            paid.question(
                key,
                cached = { kept(key, jpeg, question)?.takeIf { read(it) != null } },
                takes = { read(it) != null },
                // Asked as the reader's settings changed, the answer is under other settings, not this key's to keep; a run
                // waiting on it is under them too, so it is told answered and pays nothing. A fence refusing it lets it go
                keep = { !answeredUnder() || put(key, it) },
                chapter = chapter.key,
                spent = { spent(key) },
                ask = {
                    ended?.let { throw it }
                    ask(key)
                },
            )
        } catch (e: TranslationFailure) {
            if (e.code in TranslationRun.FATAL) ended = e
            // Any other failure would end more than the question where it is asked again ([SecondReadings])
            if (e.code.isReply) asked[key] = Came(failure = e)
            // An answer the engine could not read (cut off at its cap) is one nothing can be read from
            if (!e.code.isUnreadable) throw e
            return null
        }
        asked[key] = Came(answer)
        return answer?.let(read)
    }

    /** [ImageQuestions.whyUnanswered], as this run asked it last. */
    fun whyUnanswered(jpeg: ByteArray, prompt: String) =
        asked[keyOf(readKey, jpeg, questionOf(prompt))]?.failure ?: unread()

    private fun unread() = TranslationFailure("The question was not answered", ErrorCode.BAD_ANSWER)

    // One nothing could store counts as kept, so a run waiting on it does not pay for it with nowhere to keep it either
    private suspend fun put(key: String, answer: String) = try {
        session.put(mapOf(key to answer), chapter, stamp)
    } catch (e: TranslationFailure) {
        ended = e
        unstored = true
        notKept()
        true
    }

    /** An answer kept before as [read] makes it out, null where there is none. */
    suspend fun <T : Any> kept(jpeg: ByteArray, prompt: String, read: (String) -> T?): T? =
        questionOf(prompt).let { kept(keyOf(readKey, jpeg, it), jpeg, it) }?.let(read)

    // The series' names a question lists stay out of its key, so a name learned or edited since never pays again for
    // an answer already given, as a kept page is not read again for one
    private fun questionOf(prompt: String) =
        prompt.substringBefore(AiContract.SPELLINGS).substringBefore(AiContract.NAMES)

    // Under [key], else under its key from before, then kept under [key], as it was paid for
    private suspend fun kept(key: String, jpeg: ByteArray, question: String): String? {
        val legacy = legacyReadKey?.let { keyOf(it, jpeg, question) }
        val found = session.get(listOfNotNull(key, legacy), chapter, to)
        return found[key] ?: legacy?.let(found::get)?.also { session.refile(mapOf(key to it), chapter, stamp) }
    }

    private fun keyOf(readKey: String, jpeg: ByteArray, question: String) =
        Hash.sha256(listOf(readKey, Hash.sha256(jpeg), question).joinToString("\u0000"))
}
