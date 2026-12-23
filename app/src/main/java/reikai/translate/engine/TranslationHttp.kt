package reikai.translate.engine

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.logging.HttpLoggingInterceptor
import reikai.translate.SpendGate
import reikai.translate.Stopped
import reikai.translate.engine.TranslationResult.ErrorCode
import tachiyomi.core.common.util.lang.withIOContext
import java.io.IOException
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

/**
 * The one HTTP layer every network engine sends through: one mapping from status to [ErrorCode], one retry rule
 * (429 and 5xx, backing off, at most [RETRIES] more tries), and pacing per engine, so every caller of one engine
 * (the reader, the queue, export, browse) is spaced by [spacing] together. Nothing above it retries.
 */
class TranslationHttp(
    client: OkHttpClient,
    private val spacing: () -> Duration,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    /** How long one request may take, reading the answer included; the shared client's own when null. */
    private val timeout: () -> Duration? = { null },
) {
    private val client = client.withoutLogging()

    private val gates = mutableMapOf<Long, Gate>()

    // Built again only when the setting changes; a built client shares the shared one's connections
    @Volatile private var timed: Pair<Duration, OkHttpClient>? = null

    private fun clientFor(limit: Duration?): OkHttpClient {
        if (limit == null) return client
        timed?.takeIf { it.first == limit }?.let { return it.second }
        return client.newBuilder()
            .callTimeout(limit.toJavaDuration())
            .readTimeout(limit.toJavaDuration())
            .writeTimeout(limit.toJavaDuration())
            .build()
            .also { timed = limit to it }
    }

    private class Gate {
        val lock = Mutex()
        var last: ComparableTimeMark? = null
    }

    /**
     * [request]'s body, or a [TranslationFailure] naming why there is none. The one place money is spent: a request to
     * an engine that charges goes out only under a [SpendGate] whose callers agreed to that engine, checked after the
     * pacing wait and before each retry, since a pause or a setting can change in between.
     */
    suspend fun call(engine: TranslationEngine, request: Request): String = send(engine, request, spends = true)

    /** [request] that costs nothing whatever the engine charges for translating, such as listing its models. */
    suspend fun list(engine: TranslationEngine, request: Request): String = send(engine, request, spends = false)

    private suspend fun send(engine: TranslationEngine, request: Request, spends: Boolean): String {
        var attempt = 0
        while (true) {
            paced(engine.id)
            val gate = currentCoroutineContext()[SpendGate]
            when {
                !spends -> gate?.check()
                gate != null -> gate.check(engine)
                engine.chargesPerUse -> throw Stopped(notAgreed = true)
            }
            val (code, body, retryAfter) = try {
                withIOContext {
                    clientFor(timeout()).newCall(request).execute().use {
                        Triple(it.code, it.body.string(), it.header("Retry-After"))
                    }
                }
            } catch (e: IOException) {
                throw TranslationFailure(
                    engine.withoutTyped(e.message ?: "Network error"),
                    ErrorCode.NETWORK_ERROR,
                )
            }
            if (code in 200..299) return body
            val error = errorOf(code)
            val asked = retryAfter?.trim()?.toLongOrNull()?.seconds
            // A server asking for longer than a minute will not clear by the next try: failing now spares the wait
            if (attempt >= RETRIES || (code != 429 && code < 500) || (asked != null && asked > MAX_RETRY_AFTER)) {
                // Cut to length only once clean, or a key across the cut would leave its start
                val reason = serverMessage(body)?.let { engine.withoutTyped(startOf(it)).ifBlank { TOO_LONG } }
                    ?.take(MESSAGE_LENGTH)
                throw TranslationFailure(listOfNotNull("HTTP $code", reason).joinToString(": "), error)
            }
            delay(maxOf(BACKOFF * (1 shl attempt), asked ?: Duration.ZERO))
            attempt++
        }
    }

    private suspend fun paced(engine: Long) {
        val gate = synchronized(gates) { gates.getOrPut(engine, ::Gate) }
        gate.lock.withLock {
            val wait = gate.last?.let { spacing() - it.elapsedNow() } ?: Duration.ZERO
            if (wait.isPositive()) delay(wait)
            gate.last = timeSource.markNow()
        }
    }

    companion object {
        const val RETRIES = 2

        // A server that says how long to wait (Anthropic and OpenAI do on a 429) is waited for up to this, so a low rate tier
        // is not failed inside its own window; only the seconds form is read
        private val MAX_RETRY_AFTER = 60.seconds
        private const val MESSAGE_LENGTH = 300

        // Of a message to clean, which is searched for every typed word, however long a page the server answered with
        private const val CLEANED_LENGTH = 4_000

        // For one with no space before that cut, which may all be a key
        private const val TOO_LONG = "The server's message is too long to show"
        private val BACKOFF = 1_000.milliseconds

        /**
         * The reason a server gave in an error [body], from the field the usual APIs put it in (Anthropic, OpenAI and
         * Google nest it under `error.message`, DeepL uses `message`, LibreTranslate a bare `error`), so a person reads
         * the sentence rather than the JSON; null for a page that is not plain text, such as a proxy's HTML.
         */
        fun serverMessage(body: String): String? {
            val json = try {
                engineJson.parseToJsonElement(body) as? JsonObject
            } catch (_: SerializationException) {
                null
            }
            val error = json?.get("error")
            val field = (error as? JsonObject)?.get("message") ?: error ?: json?.get("message") ?: json?.get("detail")
            val text = (field as? JsonPrimitive)?.contentOrNull ?: body.takeIf { json == null && '<' !in it }
            return text?.trim()?.ifBlank { null }
        }

        // [message]'s start, less the word its cut falls inside, which may be the start of a key
        private fun startOf(message: String): String {
            val start = message.take(CLEANED_LENGTH)
            val cutsAWord = message.getOrNull(CLEANED_LENGTH)?.isWhitespace() == false
            return if (cutsAWord) start.dropLastWhile { !it.isWhitespace() } else start
        }

        fun errorOf(status: Int): ErrorCode = when (status) {
            401, 403 -> ErrorCode.API_KEY_INVALID
            402, 456 -> ErrorCode.QUOTA_EXCEEDED
            413 -> ErrorCode.TEXT_TOO_LONG
            429 -> ErrorCode.RATE_LIMITED
            in 500..599 -> ErrorCode.SERVICE_UNAVAILABLE
            else -> ErrorCode.UNKNOWN
        }

        /** [texts] in order, cut into batches of at most [maxCount] texts and about [maxChars] characters each. */
        fun batches(texts: List<String>, maxCount: Int, maxChars: Int): List<List<String>> {
            val out = mutableListOf<List<String>>()
            var batch = mutableListOf<String>()
            var chars = 0
            for (text in texts) {
                if (batch.isNotEmpty() && (batch.size >= maxCount || chars + text.length > maxChars)) {
                    out += batch
                    batch = mutableListOf()
                    chars = 0
                }
                batch += text
                chars += text.length
            }
            if (batch.isNotEmpty()) out += batch
            return out
        }
    }
}

/**
 * This client without the shared one's verbose logger, whose redaction knows only fixed header names: an engine's key
 * may sit in any header the user names, or in the address. NetworkHelper adds it as a network interceptor.
 */
internal fun OkHttpClient.withoutLogging(): OkHttpClient = newBuilder().apply {
    interceptors().removeAll { it is HttpLoggingInterceptor }
    networkInterceptors().removeAll { it is HttpLoggingInterceptor }
}.build()

/**
 * [name] set to [value], a key or a header the user typed, or a [TranslationFailure] naming the header alone: OkHttp
 * refuses a stray character (a pasted non-breaking or zero-width space) with a message quoting the value for every
 * header but four, and that message would reach the Settings check row, the models picker and logcat.
 */
fun Request.Builder.userHeader(name: String, value: String): Request.Builder = try {
    header(name, value)
} catch (_: IllegalArgumentException) {
    throw TranslationFailure("$name holds a character a request cannot carry", ErrorCode.API_KEY_INVALID)
}
