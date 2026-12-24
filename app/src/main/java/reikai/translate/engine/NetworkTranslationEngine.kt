package reikai.translate.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import reikai.translate.engine.TranslationResult.ErrorCode

/** A JSON string's text, null for anything else: a JSON null is never read as the word "null". */
internal fun JsonElement.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Whether [model] is one of Qwen's, whose chat template, thinking switch and boxes several rules follow. */
internal fun isQwen(model: String) = model.contains("qwen", ignoreCase = true)

/** The media type of every JSON body an engine sends. */
internal val JSON_BODY = "application/json".toMediaType()

/** Whether [address] is one a request can be sent to, so a typo reads as not set up rather than as a bad answer. */
internal fun isAddress(address: String) = address.toHttpUrlOrNull() != null

/** A translated text, which must be a JSON string; anything else makes the answer unreadable, so it is retried. */
internal fun JsonElement.answerText(): String =
    requireNotNull(stringOrNull()) { "A translation in the answer is not text" }

/**
 * What every network engine shares, so none has a rule of its own: the tags in the engine's own markup ([tags]) and
 * back, an answer of another length than was sent read as one no text can be matched to, and every failure as a
 * [TranslationResult.Error]. An engine only builds its request and reads its answer ([send]); batching and asking
 * again are [reikai.translate.PaidRequests]'.
 */
abstract class NetworkTranslationEngine(protected val http: TranslationHttp) : TranslationEngine {

    override val isOffline = false

    // Required of every network engine: unbounded, a new one would send a whole chapter in one request
    abstract override val batchCount: Int
    abstract override val batchChars: Int

    /**
     * One request's answer: a text per text sent, null for one it left unanswered, the names it met, and how it was
     * [broken].
     */
    class Answer(
        val texts: List<String?>,
        val names: List<LearnedName> = emptyList(),
        val broken: TranslationResult.Broken? = null,
    )

    /** [texts], already in this engine's markup, in one request. */
    protected abstract suspend fun send(texts: List<String>, request: TranslationRequest): Answer

    @EngineTransport
    final override suspend fun translate(request: TranslationRequest): TranslationResult {
        if (!isConfigured()) return TranslationResult.Error("$name is not set up", ErrorCode.API_KEY_MISSING)
        val sent = request.texts.map(::outgoing)
        return try {
            val answer = send(sent, request)
            // Read by position, a list of another length says nothing of which text each item answers
            require(answer.texts.size == sent.size) { "$name answered with the wrong number of texts" }
            TranslationResult.Success(answer.texts.map { it?.let(::incoming) }, answer.names, answer.broken)
        } catch (e: TranslationFailure) {
            TranslationResult.Error(e.message.orEmpty(), e.code)
        } catch (e: IllegalArgumentException) {
            // A SerializationException too, which is one
            TranslationResult.Error(wordsOf(e), ErrorCode.BAD_ANSWER)
        }
    }

    private fun outgoing(text: String) = when (tags) {
        TagHandling.XML -> TagMarkup.toXml(text)
        TagHandling.HTML -> TagMarkup.toHtml(text)
        TagHandling.AS_WRITTEN, TagHandling.NONE -> text
    }

    private fun incoming(text: String) = when (tags) {
        TagHandling.XML -> TagMarkup.fromXml(text)
        TagHandling.HTML -> TagMarkup.fromHtml(text)
        TagHandling.AS_WRITTEN, TagHandling.NONE -> text
    }
}

internal val engineJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}
