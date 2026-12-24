package reikai.translate.page

import reikai.translate.TranslationRun
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode

/**
 * [engine] asked again about one page its first reading already answered: a question that fails answers nothing, so its
 * asker keeps what it has. One [cutOff] (the network, a limit) ends the page's questions, since each of the rest would
 * wait or be billed for the same end: they take only an answer kept before, and the page is lettered from what it has
 * but never counted as read, so Retry asks them. One [refused] was answered, by nothing that can be read.
 */
internal class SecondReadings(private val engine: ImageQuestions) : ImageQuestions by engine {

    /** The failure that ended the page's second questions, null while none did. */
    var cutOff: TranslationFailure? = null
        private set

    /** The first question refused, which says why where it leaves text unanswered. */
    var refused: TranslationFailure? = null
        private set

    override suspend fun <T : Any> readAboutImage(jpeg: ByteArray, prompt: String, read: (String) -> T?): T? = try {
        opinion(jpeg, prompt, read)
    } catch (e: TranslationFailure) {
        if (e.code == ErrorCode.SERVICE_UNAVAILABLE || e.code in TranslationRun.FATAL) {
            cutOff = e
        } else if (refused == null) {
            refused = e
        }
        null
    }

    /** [readAboutImage] for a second opinion (Check readings), which only the network leaves the page short of. */
    suspend fun <T : Any> opinion(jpeg: ByteArray, prompt: String, read: (String) -> T?): T? {
        if (cutOff != null) return engine.keptAboutImage(jpeg, prompt, read)
        return try {
            engine.readAboutImage(jpeg, prompt, read)
        } catch (e: TranslationFailure) {
            if (e.code != ErrorCode.NETWORK_ERROR) throw e
            cutOff = e
            null
        }
    }
}
