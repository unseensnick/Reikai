@file:OptIn(EngineTransport::class)

package reikai.translate.engine

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.logging.HttpLoggingInterceptor
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import reikai.translate.SpendGate
import reikai.translate.Stopped
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration

/** A server's refusal reaches the user as its own sentence, never as the JSON it came in. */
class TranslationHttpTest {

    private class Engine(override val chargesPerUse: Boolean) : TranslationEngine {
        override val id = 1L
        override val name = "Paid"
        override val requiresApiKey = false
        override val isOffline = false
        override val tags = TagHandling.NONE
        override suspend fun translate(request: TranslationRequest) = error("never asked")
    }

    @Test
    fun `listing an engine's models costs nothing, so it needs no gate even on one that charges`() = runTest {
        var requests = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body("ok".toResponseBody()).build()
        }.build()
        val http = TranslationHttp(client, { Duration.ZERO }, testScheduler.timeSource)

        val _ = http.list(Engine(chargesPerUse = true), Request.Builder().url("https://mt.example/models").build())

        requests shouldBe 1
    }

    @Test
    fun `a translation request is never logged, though the shared client logs every request`() = runTest {
        val logged = mutableListOf<String>()
        val logger = HttpLoggingInterceptor { logged += it }.apply { level = HttpLoggingInterceptor.Level.HEADERS }
        val client = OkHttpClient.Builder().addInterceptor(
            logger,
        ).addNetworkInterceptor(logger).addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body("ok".toResponseBody()).build()
        }.build()
        val http = TranslationHttp(client, { Duration.ZERO }, testScheduler.timeSource)
        val request = Request.Builder().url("https://mt.example/translate?key=secret").header("X-Auth-Token", "secret")

        val _ = http.list(Engine(chargesPerUse = false), request.build())

        logged shouldBe emptyList()
    }

    enum class Added(val add: OkHttpClient.Builder.(Interceptor) -> OkHttpClient.Builder) {
        APPLICATION({ addInterceptor(it) }),
        NETWORK({ addNetworkInterceptor(it) }),
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Added::class)
    fun `the shared client's logger is taken off however it was added`(added: Added) {
        val client = OkHttpClient.Builder().(added.add)(HttpLoggingInterceptor()).build()

        val stripped = client.withoutLogging()

        (stripped.interceptors + stripped.networkInterceptors) shouldBe emptyList()
    }

    // A 429 asked again after what the server said to wait, where longer than the backoff's first second; one asking for
    // more than a minute fails at once
    @ParameterizedTest(name = "Retry-After {0}: asked again at {1} s")
    @CsvSource(nullValues = ["null"], value = ["null, 1", "5, 5", "60, 60", "3600, null", "Wed, 1"])
    fun `a 429 is asked again after the wait the server named, up to a minute`(
        retryAfter: String?,
        at: Long?,
    ) = runTest {
        val sentAt = mutableListOf<Long>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            sentAt += testScheduler.currentTime
            val busy = sentAt.size == 1
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (busy) 429 else 200)
                .message("").apply { if (busy && retryAfter != null) header("Retry-After", retryAfter) }
                .body("ok".toResponseBody()).build()
        }.build()
        val http = TranslationHttp(client, { Duration.ZERO }, testScheduler.timeSource)

        val _ = runCatching { http.call(Engine(false), Request.Builder().url("https://mt.example/t").build()) }

        sentAt shouldBe listOfNotNull(0L, at?.times(1_000))
    }

    // The server answers 429 first where [busyFirst], then 200; [agreement] is what the gate's callers agreed to,
    // which [revokedOnRetry] withdraws after the first answer, as a setting changed during the backoff would
    @ParameterizedTest(name = "charges {0}, gate {1}, busy first {2}, revoked on retry {3}: sent {4}, refused {5}")
    @CsvSource(
        "false, absent, false, false, 1, false",
        "true, absent, false, false, 0, true",
        "true, agreed, false, false, 1, false",
        "true, refused, false, false, 0, true",
        "true, agreed, true, false, 2, false",
        "true, agreed, true, true, 1, true",
        "false, agreed, true, true, 2, false",
    )
    fun `a request to an engine that charges goes out only while a caller agreed to it, checked before each retry`(
        charges: Boolean,
        gate: String,
        busyFirst: Boolean,
        revokedOnRetry: Boolean,
        sent: Int,
        refused: Boolean,
    ) = runTest {
        var agreed = gate == "agreed"
        var requests = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            if (revokedOnRetry) agreed = false
            val code = if (busyFirst && requests == 1) 429 else 200
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body("ok".toResponseBody()).build()
        }.build()
        val http = TranslationHttp(client, { Duration.ZERO }, testScheduler.timeSource)
        val call = suspend { http.call(Engine(charges), Request.Builder().url("https://mt.example/t").build()) }
        val spend = SpendGate({ true }) { agreed }

        val context = mapOf("absent" to EmptyCoroutineContext, "agreed" to spend, "refused" to spend).getValue(gate)

        val outcome = runCatching { withContext(context) { call() } }

        requests shouldBe sent
        (outcome.exceptionOrNull() as? Stopped)?.notAgreed shouldBe refused.takeIf { it }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("bodies")
    fun `an error body gives the server's own reason`(shape: String, body: String, reason: String?) {
        TranslationHttp.serverMessage(body) shouldBe reason
    }

    companion object {
        @JvmStatic
        fun bodies() = listOf(
            Arguments.of(
                "nested under error, as Anthropic and OpenAI send it",
                """{"type":"error","error":{"type":"invalid_request_error","message":"Key not scoped."}}""",
                "Key not scoped.",
            ),
            Arguments.of(
                "a top-level message, as DeepL sends it",
                """{"message":"Quota exceeded"}""",
                "Quota exceeded",
            ),
            Arguments.of(
                "a bare error, as LibreTranslate sends it",
                """{"error":"Invalid API key"}""",
                "Invalid API key",
            ),
            Arguments.of("plain text", "Service Unavailable", "Service Unavailable"),
            Arguments.of("a proxy's HTML page", "<html><body>502</body></html>", null),
            Arguments.of("JSON with no reason in it", """{"status":500}""", null),
        )

        @JvmStatic
        fun keys() = listOf(
            Arguments.of("a plain key", "sk-secret", false),
            Arguments.of("a pasted non-breaking space", "sk-secret\u00a0", true),
            Arguments.of("a zero-width space", "sk-\u200bsecret", true),
            Arguments.of("a newline", "sk-secret\n", true),
        )
    }

    @ParameterizedTest(name = "{0}: refused {2}")
    @MethodSource("keys")
    fun `a key or header with a character a request cannot carry is refused by the header's name, never its value`(
        what: String,
        key: String,
        refused: Boolean,
    ) {
        val builder = Request.Builder().url("https://example.com")
        val failure = runCatching { builder.userHeader("x-api-key", key) }.exceptionOrNull()

        (failure != null) shouldBe refused
        if (failure != null) {
            (failure as TranslationFailure).code shouldBe TranslationResult.ErrorCode.API_KEY_INVALID
            failure.message!!.contains("sk-secret") shouldBe false
        } else {
            builder.build().header("x-api-key") shouldBe key
        }
    }
}
