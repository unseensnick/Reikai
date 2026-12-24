@file:OptIn(EngineTransport::class)

package reikai.translate.engine

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.test.TestScope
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
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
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

    // The Settings check row and the models picker show an engine's own words, which can quote where it was asked
    @ParameterizedTest(name = "{0}, answered {1}")
    @CsvSource(
        "https://mt.example/sk-secret/v1, 404: no route /sk-secret/v1",
        "https://mt.example?sk=sk-secret, 400: sk-secret is not a key",
        "https://mt.example?sk-abcdef, 400: sk-abcdef is not a parameter",
        "https://user:sk-secret@mt.example, 400: for user:sk-secret",
        "https://mt.example/sk%2Dsecret, 404: no route /sk-secret",
        "https://mt.example/sk-secret%2F, 404: at %2Fsk-secret%252F",
        "https://mt.example/sk-secret, 200: [sk-secret",
        "https://mt.example/sk-secret, 400: LONGsk-secret",
        "https://mt.example/sk-secret, 200: CUTsk-secretLONG",
    )
    fun `a failure never quotes what the address asked holds beyond its host`(address: String, answer: String) =
        runTest {
            val (code, body) = answer.split(": ")
            val engine =
                libreAnswering(
                    address,
                    code.toInt(),
                    body.replace("LONG", "x".repeat(292)).replace("CUT", "x".repeat(26)),
                )

            val failure = engine.translate(TranslationRequest(listOf("a"), "ko", "en")) as TranslationResult.Error

            failure.message shouldNotContain "sk-"
        }

    // A key of letters alone reads as a word, so it is looked for as one
    @ParameterizedTest(name = "{0}, answered {1}")
    @CsvSource(
        "https://mt.example/hushword/v1, no route /hushword/v1",
        "https://mt.example?sk=hushword, hushword is not a key",
        "https://mt.example?sk=hushword&v=2, for ?sk=hushword&v=2",
        "https://mt.example?hushword, HUSHWORD is not a parameter",
        "https://mt.example?hushword=, hushword is empty",
        "https://user:hushword@mt.example, for user:hushword",
        "https://mt.example/v1/hush, at %2Fv1%2Fhush%2F",
        "https://mt.example/v1/hush, line one\\nhush",
        "https://mt.example?q={text}&sk=hushword, no hushword",
        "https://mt.example?sk=Bearer%20hushword, no hushword",
    )
    fun `a key of letters alone is never quoted either`(address: String, answer: String) = runTest {
        val failure = failureOf(libreAnswering(address, 400, answer))

        failure.lowercase() shouldNotContain "hush"
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(
        "https://mt.example/v1, The model is not loaded at mt.example, The model is not loaded at mt.example",
        "https://mt.example?text=on&sk=sk-secret, Could not read text sk-secret, Could not read text …",
        "https://mt.example/translate, Could not translate text, Could not translate text",
        "https://mt.example/api/late, Could not translate rapidly, Could not translate rapidly",
        "https://mt.example/ate, Could not translate ate, Could not translate …",
    )
    fun `a failure keeps the server's own words`(address: String, answer: String, shown: String) = runTest {
        failureOf(libreAnswering(address, 400, answer)) shouldBe "HTTP 400: $shown"
    }

    @Test
    fun `a failure keeps the words of a provider's own address`() = runTest {
        val engine = answering(400, "No sk-secret under v1beta openai") { http, preferences ->
            preferences.aiPreset().set(AiPreset.GEMINI.name)
            preferences.aiBaseUrl(AiPreset.GEMINI.name).set(AiPreset.GEMINI.baseUrl + "/sk-secret")
            AiEngine(http, preferences)
        }

        val failure = runCatching { engine.models() }.exceptionOrNull()

        failure?.message shouldBe "HTTP 400: No … under v1beta openai"
    }

    // Quoted back in part: without its scheme word, or the one value of a request that a service refused
    @ParameterizedTest(name = "headers {0}, request {1}, answered {2}")
    @MethodSource("typedElsewhere")
    fun `a failure never quotes a header's value or what the request template holds`(
        headers: String,
        template: String,
        answer: String,
    ) = runTest {
        val engine = answering(400, answer) { http, preferences ->
            preferences.customHttpUrl().set("https://mt.example")
            preferences.customHttpHeaders().set(headers)
            preferences.customHttpTemplate().set(template)
            CustomHttpEngine(http, preferences)
        }

        val failure = failureOf(engine).lowercase()

        failure shouldNotContain "sk-"
        failure shouldNotContain "hush"
    }

    @Test
    fun `a failure keeps the words the request template names its fields by`() = runTest {
        val engine = answering(400, "No text in source or target sk-secret") { http, preferences ->
            preferences.customHttpUrl().set("https://mt.example")
            preferences.customHttpTemplate()
                .set("""{"text": {text}, "source": "{source}", "target": "{target}", "sk": "sk-secret"}""")
            CustomHttpEngine(http, preferences)
        }

        failureOf(engine) shouldBe "HTTP 400: No text in source or target …"
    }

    // A template mostly holds an ordinary prompt, whose words the server's own message is made of
    @ParameterizedTest(name = "template value {0}, answered {1}")
    @CsvSource(
        "'\"Do not translate names, keep the tags\"', The model does not keep names, The model does not keep names",
        "'\"Do not translate names\"', Refused: Do not translate names, Refused: …",
        "'\"Do not translate\"', It does not translate, It does … …",
        "'\"Sign every call with sk-one now\"', sk-one is refused, … is refused",
        "'\"Sign every call with one2 now\"', one2 is refused now, … is refused now",
        "'\"Sign every call with one2.\"', one2 is refused, … is refused",
        "'\"Sign every call with abCD:efGH now\"', abCD:efGH is refused, … is refused",
        "'\"Names don’t change in any line\"', It don’t change, It don’t change",
        "'\"Sign every call with abcdefghijklmnop now\"', abcdefghijklmnop is refused, … is refused",
        "'\"Sign every call with abcdefghijklmno now\"', abcdefghijklmno is refused, abcdefghijklmno is refused",
        "'\"हिन्दी में साफ़ अनुवाद दो\"', हिन्दी में, हिन्दी में",
        "'\"user=bob&pass=hushword&mode=fast\"', bob and hushword is refused, … and … is refused",
        "'\"send the call with pass = hushword please\"', hushword is refused, … is refused",
        "'\"send the call as user:bob pass:hushword\"', hushword is refused, … is refused",
        "'\"{\\\"pass\\\":\\\"hushword\\\",\\\"mode\\\":\\\"fast\\\",\\\"user\\\":\\\"bob\\\"}\"', " +
            "hushword is refused, … is refused",
        "'\"Rules: translate every line and keep names\"', It does not translate, It does not translate",
        "9041, 9041 is refused, … is refused",
        "904, 904 is refused, 904 is refused",
        "'[-90.41]', -90.41 is refused, … is refused",
        "true, true is refused, true is refused",
    )
    fun `a failure hides what the template holds whole, and of a prompt's words only what looks like a key`(
        value: String,
        answer: String,
        shown: String,
    ) = runTest {
        val engine = answering(400, answer) { http, preferences ->
            preferences.customHttpUrl().set("https://mt.example")
            preferences.customHttpTemplate().set("""{"q": {text}, "p": $value}""")
            CustomHttpEngine(http, preferences)
        }

        failureOf(engine) shouldBe "HTTP 400: $shown"
    }

    // Cleaned whole, a page of megabytes is searched for every spelling of every typed word. Each long filler word is
    // hidden as one character, so what lies at the first cut comes within the last one
    @ParameterizedTest(name = "{0} characters of a key before the cut")
    @ValueSource(ints = [0, 1, 5, 8, 9])
    fun `a long message is cut before it is cleaned, and never within a key`(before: Int) = runTest {
        val key = "sk-secret"
        val filler = "y".repeat(39)
        val start = "$filler ".repeat(99).padEnd(4_000 - before - 1, '.') + " "
        val engine = libreAnswering("https://mt.example/$key/$filler", 400, "$start$key tail")

        val failure = failureOf(engine)

        failure shouldNotContain "sk"
        failure shouldNotContain "tail"
    }

    // Its cut falls inside one word that may be a key, so no part of it can be shown
    @Test
    fun `a long message with no space in it is named, never quoted or left empty`() = runTest {
        val engine = libreAnswering("https://mt.example", 400, "{" + "y".repeat(5_000))

        failureOf(engine) shouldBe "HTTP 400: The server's message is too long to show"
    }

    private suspend fun failureOf(engine: TranslationEngine) =
        (engine.translate(TranslationRequest(listOf("a"), "ko", "en")) as TranslationResult.Error).message

    // OkHttp refuses such an address with a message quoting it
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["sk-secret", "user:sk-secret@mt.example", "mt.example/v1?api_key=sk-secret"])
    fun `listing the models of an address no request can be sent to never quotes it`(address: String) = runTest {
        val preferences = TranslationPreferences(EmittingPreferenceStore()).apply { aiBaseUrl("OPENAI").set(address) }
        val engine = AiEngine(TranslationHttp(OkHttpClient(), { Duration.ZERO }), preferences)

        val failure = runCatching { engine.models() }.exceptionOrNull()

        (failure is TranslationFailure) shouldBe true
        failure!!.message!! shouldNotContain "sk-"
    }

    private fun TestScope.libreAnswering(address: String, code: Int, body: String) =
        answering(code, body) { http, preferences ->
            preferences.libreTranslateUrl().set(address)
            LibreTranslateEngine(http, preferences)
        }

    private fun TestScope.answering(
        code: Int,
        body: String,
        engine: (TranslationHttp, TranslationPreferences) -> TranslationEngine,
    ): TranslationEngine {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body(body.toResponseBody()).build()
        }.build()
        return engine(
            TranslationHttp(client, { Duration.ZERO }, testScheduler.timeSource),
            TranslationPreferences(EmittingPreferenceStore()),
        )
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

        private const val PLAIN = """{"q": {text}}"""

        @JvmStatic
        fun typedElsewhere() = listOf(
            Arguments.of("X-Id: Bearer sk-secret", PLAIN, "sk-secret is refused"),
            Arguments.of("X-Id: Bearer hushword", PLAIN, "hushword is refused"),
            Arguments.of("X-Id: id=sk-one; mark=hushword", PLAIN, "neither sk-one nor hushword"),
            Arguments.of("", """{"q": {text}, "sk": "sk-secret"}""", "sk-secret is refused"),
            Arguments.of("", """{"q": {text}, "sk": {"deep": ["hushword"]}}""", "hushword is refused"),
            Arguments.of("", """{"q": {text}, "sk": "Bearer hushword"}""", "hushword is refused"),
            Arguments.of("", """{"q": {text}, "sk": "hushword",}""", "hushword is refused"),
            Arguments.of("", "q={text}&sk=hushword&id=sk-secret", "neither sk-secret nor hushword"),
            Arguments.of("", """{"q": {text}, "sk": hushword}""", "hushword is refused"),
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
