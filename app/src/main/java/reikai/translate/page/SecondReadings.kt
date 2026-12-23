package reikai.translate.page

import eu.kanade.tachiyomi.util.lang.Hash
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode

/**
 * [engine] asked again about one page its first reading already answered: a question the network cuts off answers
 * nothing, so its asker keeps the first reading, and the page is told [cutOff], so it is lettered from what it has
 * but never counted as read. Nothing is kept of it, so Retry asks it again. Any other failure is thrown as it was.
 */
internal class SecondReadings(private val engine: ImageQuestions) : ImageQuestions by engine {

    /** The first failure of the network among the page's second questions, null while none was cut off. */
    var cutOff: TranslationFailure? = null
        private set

    // A question cut off is not asked twice for one page: a charging engine's repeat fails as unanswered ([ImageAnswers])
    private val cut = mutableSetOf<Pair<String, String>>()

    override suspend fun <T : Any> readAboutImage(jpeg: ByteArray, prompt: String, read: (String) -> T?): T? {
        val question = Hash.sha256(jpeg) to prompt
        if (question in cut) return null
        return try {
            engine.readAboutImage(jpeg, prompt, read)
        } catch (e: TranslationFailure) {
            if (e.code != ErrorCode.NETWORK_ERROR) throw e
            cut += question
            if (cutOff == null) cutOff = e
            null
        }
    }
}
