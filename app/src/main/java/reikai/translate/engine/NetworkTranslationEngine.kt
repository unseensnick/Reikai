package reikai.translate.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import reikai.translate.Stopped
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
 * What every network engine shares, so none has a rule of its own: batching by request size, the tags in the
 * engine's own markup ([tags]) and back, a batch answered with the wrong count or unreadably retried one unit at a
 * time, and every failure as a [TranslationResult.Error]. An engine only builds its request and reads its answer
 * ([send]).
 */
abstract class NetworkTranslationEngine(protected val http: TranslationHttp) : TranslationEngine {

    override val isOffline = false

    protected abstract val maxBatchCount: Int
    protected abstract val maxBatchChars: Int

    /** One request's answer: a text per text sent, and the names it met. */
    class Answer(val texts: List<String>, val names: List<LearnedName> = emptyList())

    /** [texts], already in this engine's markup, in one request. */
    protected abstract suspend fun send(texts: List<String>, request: TranslationRequest): Answer

    override suspend fun translate(request: TranslationRequest): TranslationResult {
        if (!isConfigured()) return TranslationResult.Error("$name is not set up", ErrorCode.API_KEY_MISSING)
        val answers = mutableListOf<Answer>()
        // Each batch is paid for as it lands, so one failing, or nobody wanting the rest, keeps those before it
        val failure = try {
            TranslationHttp.batches(request.texts, maxBatchCount, maxBatchChars).forEach { batch ->
                val sent = batch.map(::outgoing)
                val answer = readable { send(sent, request) }?.takeIf { it.texts.size == sent.size }
                    ?: one(sent, request)
                answers += Answer(answer.texts.map(::incoming), answer.names)
            }
            null
        } catch (e: Stopped) {
            if (answers.isEmpty()) throw e
            e
        } catch (e: TranslationFailure) {
            TranslationResult.Error(e.message.orEmpty(), e.code)
        } catch (e: IllegalArgumentException) {
            // A SerializationException too, which is one
            TranslationResult.Error(e.message.orEmpty(), ErrorCode.BAD_ANSWER)
        }
        val texts = answers.flatMap { it.texts }
        val names = answers.flatMap { it.names }.distinctBy { it.source }
        return when {
            failure == null -> TranslationResult.Success(texts, names)
            failure is TranslationResult.Error && texts.isEmpty() -> failure
            else -> TranslationResult.Partial(
                texts + List(request.texts.size - texts.size) { null },
                failure as? TranslationResult.Error,
                names,
            )
        }
    }

    /** [send]'s answer, or null when it could not be read; a small model sometimes answers outside the contract. */
    private inline fun readable(send: () -> Answer): Answer? = try {
        send()
    } catch (_: IllegalArgumentException) {
        // A SerializationException too, which is one
        null
    }

    /**
     * A batch whose answer had the wrong count or could not be read, sent again a unit at a time; failed instead on an
     * engine that charges, which is never asked again without a tap.
     */
    private suspend fun one(sent: List<String>, request: TranslationRequest): Answer {
        val again = Spending.mayAskAgain(this)
        if (!again) throw TranslationFailure("$name's answer could not be read", ErrorCode.BAD_ANSWER)
        val answers = sent.map { text ->
            send(listOf(text), request).takeIf { it.texts.size == 1 }
                ?: throw TranslationFailure("$name answered with the wrong number of texts", ErrorCode.BAD_ANSWER)
        }
        return Answer(
            answers.map {
                it.texts.single()
            },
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
