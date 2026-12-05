package reikai.novel.translate.engine

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import reikai.novel.translate.engine.TranslationResult.ErrorCode

/** A JSON string's text, null for anything else: a JSON null is never read as the word "null". */
internal fun JsonElement.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/** A translated text, which must be a JSON string; anything else makes the answer unreadable, so it is retried. */
internal fun JsonElement.answerText(): String =
    requireNotNull(stringOrNull()) { "A translation in the answer is not text" }

/**
 * What every network engine shares, so none has a rule of its own: batching by request size, the tags in the
 * engine's own markup ([tags]) and back, a batch answered with the wrong count or unreadably retried one unit at a
 * time, and every failure as a [TranslationResult.Error]. An engine only builds its request and reads its answer
 * ([send]).
 */
abstract class NetworkTranslationEngine(protected val http: TranslationHttp) : TranslationEngine {

    override val isRateLimited = true
    override val isOffline = false

    protected abstract val maxBatchCount: Int
    protected abstract val maxBatchChars: Int

    /** One request's answer: a text per text sent, the language the engine found, and the names it met. */
    class Answer(val texts: List<String>, val detected: String? = null, val names: List<LearnedName> = emptyList())

    /** [texts], already in this engine's markup, in one request. */
    protected abstract suspend fun send(texts: List<String>, request: TranslationRequest): Answer

    override suspend fun translate(request: TranslationRequest): TranslationResult {
        if (!isConfigured()) return TranslationResult.Error("$name is not set up", ErrorCode.API_KEY_MISSING)
        return try {
            val answers = TranslationHttp.batches(request.texts, maxBatchCount, maxBatchChars).map { batch ->
                val sent = batch.map(::outgoing)
                val answer = readable { send(sent, request) }?.takeIf { it.texts.size == sent.size }
                    ?: one(sent, request)
                Answer(answer.texts.map(::incoming), answer.detected, answer.names)
            }
            TranslationResult.Success(
                answers.flatMap { it.texts },
                answers.firstNotNullOfOrNull { it.detected },
                answers.flatMap { it.names }.distinctBy { it.source },
            )
        } catch (e: TranslationFailure) {
            TranslationResult.Error(e.message.orEmpty(), e.code)
        } catch (e: SerializationException) {
            TranslationResult.Error(e.message.orEmpty(), ErrorCode.BAD_ANSWER)
        } catch (e: IllegalArgumentException) {
            TranslationResult.Error(e.message.orEmpty(), ErrorCode.BAD_ANSWER)
        }
    }

    /** [send]'s answer, or null when it could not be read; a small model sometimes answers outside the contract. */
    private inline fun readable(send: () -> Answer): Answer? = try {
        send()
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /** A batch whose answer had the wrong count or could not be read, sent again a unit at a time. */
    private suspend fun one(sent: List<String>, request: TranslationRequest): Answer {
        val answers = sent.map { text ->
            send(listOf(text), request).takeIf { it.texts.size == 1 }
                ?: throw TranslationFailure("$name answered with the wrong number of texts", ErrorCode.BAD_ANSWER)
        }
        return Answer(
            answers.map {
                it.texts.single()
            },
            answers.firstNotNullOfOrNull { it.detected },
            answers.flatMap { it.names },
        )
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
