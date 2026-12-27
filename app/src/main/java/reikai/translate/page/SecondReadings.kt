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
        asked(jpeg, prompt, read)
    } catch (e: TranslationFailure) {
        if (e.code == ErrorCode.SERVICE_UNAVAILABLE || e.code in TranslationRun.FATAL) {
            cutOff = e
        } else if (refused == null) {
            refused = e
        }
        null
    }

    /**
     * [readAboutImage] for a question that only refines what the page is read as. Where that [stands] whatever the
     * reply, as English the region already has does, any reply is kept, or each Retry would pay for it again, but one
     * with nothing in it, which can be a passing fault. Else only one [read] makes something of, so [read] refuses
     * whatever its asker would not use: kept, that would be replayed on every Retry while the region, still without
     * English, holds the page back.
     */
    suspend fun <T : Any> refined(jpeg: ByteArray, prompt: String, stands: Boolean, read: (String) -> T?): T? =
        if (stands) readAboutImage(jpeg, prompt, ::anyReply)?.let(read) else readAboutImage(jpeg, prompt, read)

    /** [refined] for a second opinion (Check readings), which only the network leaves the page short of. */
    suspend fun <T : Any> opinion(jpeg: ByteArray, prompt: String, stands: Boolean, read: (String) -> T?): T? =
        if (stands) asked(jpeg, prompt, ::anyReply)?.let(read) else asked(jpeg, prompt, read)

    private fun anyReply(reply: String) = reply.takeIf(String::isNotBlank)

    private suspend fun <T : Any> asked(jpeg: ByteArray, prompt: String, read: (String) -> T?): T? {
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
