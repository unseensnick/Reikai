@file:OptIn(EngineTransport::class)

package reikai.translate.engine

import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.FormBody
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.library.StoredType
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.Ask
import reikai.translate.Asked
import reikai.translate.ChapterKey
import reikai.translate.PaidRequests
import reikai.translate.SpendGate
import reikai.translate.mlkit.NanoStatus
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Each engine's request and answer against its documented shape, over a transport answering canned bodies. */
class TranslationEnginesTest {

    private val sent = mutableListOf<Request>()
    private val answers = ArrayDeque<Pair<Int, String>>()
    private val readTimeouts = mutableListOf<Int>()

    private val client = OkHttpClient.Builder().addInterceptor(
        Interceptor { chain ->
            sent += chain.request()
            readTimeouts += chain.readTimeoutMillis()
            val (code, body) = answers.removeFirst()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        },
    ).build()

    private val preferences = TranslationPreferences(EmittingPreferenceStore())

    private fun TestScope.http(spacing: Duration = Duration.ZERO) = TranslationHttp(client, {
        spacing
    }, testScheduler.timeSource)

    private fun Request.text() = Buffer().also { body!!.writeTo(it) }.readUtf8()

    private fun request(vararg texts: String) = TranslationRequest(texts.toList(), "ko", "en")

    // Asked as a caller asks, its batches and re-asks included
    private suspend fun TranslationEngine.asked(request: TranslationRequest) = PaidRequests().translate(this, request)

    // As a chapter asks: each text as kept, and how the call ended
    private suspend fun TranslationEngine.kept(request: TranslationRequest): Pair<List<String?>, Asked.End?> {
        val asks = request.texts.map { Ask(it, it) }
        val asked = PaidRequests().texts(this, asks, {
            request.copy(texts = it)
        }, { emptyMap() }, { _, it -> it }, { true })
        return asks.map { asked.answers[it] } to asked.end
    }

    // A Messages answer as Claude sends it, an empty thinking block before the text
    private fun claude(text: String) = buildJsonObject {
        put("stop_reason", "end_turn")
        putJsonArray("content") {
            addJsonObject {
                put("type", "thinking")
                put("thinking", "")
            }
            addJsonObject {
                put("type", "text")
                put("text", text)
            }
        }
    }.toString()

    @ParameterizedTest(name = "{0} with key ''{1}'' charges: {2}")
    @CsvSource(
        "CUSTOM, '', false",
        "CUSTOM, sk-x, true",
        "OPENAI, '', true",
    )
    fun `an AI server charges when its preset needs a key or one is set`(
        preset: AiPreset,
        key: String,
        charges: Boolean,
    ) {
        preferences.aiPreset().set(preset.name)
        preferences.aiApiKey(preset.name).set(key)

        AiEngine(mockk(relaxed = true), preferences).chargesPerUse shouldBe charges
    }

    @ParameterizedTest(name = "translation on {0}: an engine in use {1}")
    @CsvSource("true, true", "false, false")
    fun `the picked engine is in use only while translation is switched on`(
        on: Boolean,
        inUse: Boolean,
    ) = runTest(AGREED) {
        preferences.engineId().set(GoogleFreeEngine.ID)
        preferences.enabled().set(on)
        val engines = TranslationEngines(
            { mockk(relaxed = true) },
            preferences,
            mockk { every { included } returns false },
            mockk { every { included } returns false },
            mockk(),
            backgroundScope,
        )

        (engines.inUse() != null) shouldBe inUse
    }

    /** A chapter waiting on either engine's model hears of it only through the engines together. */
    @ParameterizedTest(name = "engine {0}")
    @ValueSource(longs = [MlKitEngine.ID, GeminiNanoEngine.ID])
    fun `an on-device engine's model landing is announced for the chapters waiting on it`(id: Long) = runTest {
        val engines = TranslationEngines(
            { mockk(relaxed = true) },
            preferences,
            mockk(relaxed = true) {
                every { included } returns true
                every { supports(any()) } returns true
            },
            mockk(relaxed = true) {
                every { included } returns true
                coEvery { status() } returns NanoStatus.DOWNLOADING
                coEvery { download() } returns true
            },
            mockk(),
            backgroundScope,
        )
        var announced = 0
        backgroundScope.launch { engines.modelsChanged.collect { announced++ } }
        runCurrent()

        val _ = engines.all.first { it.id == id }.readiness("ko", "en")
        runCurrent()

        announced shouldBeGreaterThan 0
    }

    @ParameterizedTest(name = "on-device code in the build: {0}")
    @ValueSource(booleans = [true, false])
    fun `About translation leaves out the on-device engines a build has no code for`(included: Boolean) = runTest {
        val engines = TranslationEngines(
            { mockk(relaxed = true) },
            preferences,
            mockk(relaxed = true) { every { this@mockk.included } returns included },
            mockk(relaxed = true) { every { this@mockk.included } returns included },
            mockk(),
            backgroundScope,
        )

        engines.leftOut shouldBe mapOf(true to emptySet(), false to setOf(MlKitEngine.ID, GeminiNanoEngine.ID))
            .getValue(included)
    }

    @Test
    fun `About translation lists every engine by its own name and every AI provider by its label`() = runTest(AGREED) {
        val engines = TranslationEngines(
            { mockk(relaxed = true) },
            preferences,
            mockk(relaxed = true) { every { included } returns true },
            mockk(relaxed = true) { every { included } returns true },
            mockk(),
            backgroundScope,
        )
        val shown = engines.all.filterNot { it is AiEngine }.map { it.id to it.name } +
            AiPreset.entries.map { AiEngine.ID to it.label }

        shown.filterNot { (id, name) -> EngineService.entries.any { it.engineId == id && it.title == name } } shouldBe
            emptyList()
    }

    @Test
    fun `Claude is sent the contract as its system prompt, the context and units in one turn, and no sampling`() =
        runTest(AGREED) {
            preferences.claudeApiKey().set("ck")
            answers += 200 to claude("""{"translations":["A","B"]}""")

            val result = ClaudeEngine(http(), preferences)
                .asked(request("가", "나").copy(context = listOf(ContextUnit("앞"))))

            val call = sent.single()
            val body = engineJson.parseToJsonElement(call.text()).jsonObject
            val turn = body.getValue("messages").jsonArray.single().jsonObject
            result shouldBe TranslationResult.Success(listOf("A", "B"))
            call.header("x-api-key") shouldBe "ck"
            call.header("anthropic-version") shouldBe "2026-10-21"
            body.getValue("system").jsonPrimitive.content shouldContain AiContract.CONTRACT.trim()
            turn.getValue("role").jsonPrimitive.content shouldBe "user"
            turn.getValue("content").jsonArray.map { it.jsonObject.getValue("text").jsonPrimitive.content } shouldBe
                listOf(
                    AiContract.CONTEXT_LEAD + "앞",
                    "Translate each string from Korean to English:\n" + """{"1":"가","2":"나"}""",
                )
            body.keys shouldBe setOf("model", "max_tokens", "system", "messages", "output_config")
        }

    @Test
    fun `free Google is sent a batch as one text in a form body and read back split where it was joined`() =
        runTest(AGREED) {
            // Its sentences as the live endpoint answers them, each line's break kept at its end
            answers += 200 to """[[["One.\n","하나.\n",null,null,10],["Two.","둘.",null,null,10]],null,"ko",null]"""

            val result = GoogleFreeEngine(http()).asked(request("하나.", "둘."))

            val call = sent.single()
            result shouldBe TranslationResult.Success(listOf("One.", "Two."))
            (call.url.queryParameter("client") to (call.body as FormBody).value(0)) shouldBe ("gtx" to "하나.\n둘.")
        }

    @Test
    fun `free Google sends a text with line breaks of its own alone and reads it back whole`() = runTest(AGREED) {
        answers += 200 to """[[["One.\n","하나.\n",null,null,10],["Two.","둘.",null,null,10]],null,"ko",null]"""
        answers += 200 to """[[["Three.","셋.",null,null,10]],null,"ko",null]"""

        val result = GoogleFreeEngine(http()).asked(request("하나.\n둘.", "셋."))

        result shouldBe TranslationResult.Success(listOf("One.\nTwo.", "Three."))
        sent.map { (it.body as FormBody).value(0) } shouldBe listOf("하나.\n둘.", "셋.")
    }

    @Test
    fun `free Google sends apart only the texts with line breaks of their own, all kept in order`() = runTest(AGREED) {
        answers += 200 to """[[["Two.\n","둘.\n",null,null,10],["Half.","반.",null,null,10]],null,"ko",null]"""
        answers += 200 to """[[["One.\n","하나.\n",null,null,10],["Three.","셋.",null,null,10]],null,"ko",null]"""

        val result = GoogleFreeEngine(http()).asked(request("하나.", "둘.\n반.", "셋."))

        result shouldBe TranslationResult.Success(listOf("One.", "Two.\nHalf.", "Three."))
        sent.map { (it.body as FormBody).value(0) } shouldBe listOf("둘.\n반.", "하나.\n셋.")
    }

    // A line too many or too few may be anywhere, so none is matched to a joined text; the one sent alone is kept
    @ParameterizedTest(name = "joined texts answered as {0}")
    @ValueSource(strings = ["One.\\n\\nThree.", "One. Three."])
    fun `free Google miscounting its joined texts asks only those again, one at a time`(miscounted: String) =
        runTest(AGREED) {
            answers += 200 to """[[["Two.\n","둘.\n",null,null,10],["Half.","반.",null,null,10]],null,"ko",null]"""
            answers += 200 to """[[["$miscounted","하나.\n셋.",null,null,10]],null,"ko",null]"""
            answers += 200 to """[[["First.","하나.",null,null,10]],null,"ko",null]"""
            answers += 200 to """[[["Third.","셋.",null,null,10]],null,"ko",null]"""

            val result = GoogleFreeEngine(http()).asked(request("하나.", "둘.\n반.", "셋."))

            result shouldBe TranslationResult.Success(listOf("First.", "Two.\nHalf.", "Third."))
            sent.map { (it.body as FormBody).value(0) } shouldBe listOf("둘.\n반.", "하나.\n셋.", "하나.", "셋.")
        }

    // A chapter's text is anything: a placeholder's own name, or what a regex replacement would read as a group
    @ParameterizedTest(name = "GET {0}")
    @ValueSource(booleans = [false, true])
    fun `a placeholder's name inside a text reaches a custom service as written`(get: Boolean) = runTest(AGREED) {
        val text = "Write \"{text}\" from {source} to {target}, {texts}, \$1 \${text} C:\\n"
        preferences.customHttpUrl().set("https://mt.example/api" + if (get) "?q={text}&to={target}" else "")
        preferences.customHttpMethod().set(if (get) "GET" else "POST")
        preferences.customHttpTemplate().set("""{"q": {texts}, "first": {text}, "to": "{target}"}""")
        preferences.customHttpPath().set("")
        answers += 200 to """["A"]"""

        val _ = CustomHttpEngine(http(), preferences).asked(request(text))

        val call = sent.single()
        val received = if (get) {
            listOf(call.url.queryParameter("q"), call.url.queryParameter("to"))
        } else {
            val body = engineJson.parseToJsonElement(call.text()).jsonObject
            (body.getValue("q").jsonArray + body.getValue("first") + body.getValue("to"))
                .map { it.jsonPrimitive.content }
        }
        received shouldBe if (get) listOf(text, "en") else listOf(text, text, "en")
    }

    @Test
    fun `a custom service is sent its request filled in and read at its answer path`() = runTest(AGREED) {
        preferences.customHttpUrl().set("https://mt.example/api")
        preferences.customHttpHeaders().set("X-Team: novels\nnot a header")
        preferences.customHttpTemplate().set("""{"q": {texts}, "to": "{target}"}""")
        preferences.customHttpPath().set("data.items")
        answers += 200 to """{"data":{"items":[{"translatedText":"A"},{"text":"B"}]}}"""

        val result = CustomHttpEngine(http(), preferences).asked(request("가", "나"))

        val call = sent.single()
        result shouldBe TranslationResult.Success(listOf("A", "B"))
        (call.text() to call.header("X-Team")) shouldBe ("""{"q": ["가","나"], "to": "en"}""" to "novels")
    }

    // A free server of the user's own may need a format header; a credential in any header means one that bills
    @ParameterizedTest(name = "key \"{0}\", headers \"{1}\": charges {2}")
    @CsvSource(
        "'', '', false",
        "'', Content-Type: application/json, false",
        "'', Authorization: Bearer abc, true",
        "'', x-api-key: abc, true",
        "'', Content-Type: application/json|X-Auth-Token: abc, true",
        "abc, Content-Type: application/json, true",
    )
    fun `a custom service charges when its key or a header carries a credential`(
        key: String,
        headers: String,
        charges: Boolean,
    ) = runTest(AGREED) {
        preferences.customHttpApiKey().set(key)
        // One header a line, written with | here
        preferences.customHttpHeaders().set(headers.replace('|', '\n'))

        CustomHttpEngine(http(), preferences).chargesPerUse shouldBe charges
    }

    // The address and the request carry credentials too, so both reach the charging rule
    @ParameterizedTest(name = "address \"{0}\", request \"{1}\": charges {2}")
    @CsvSource(
        "https://mt.example/t, '{\"q\": {texts}}', false",
        "https://mt.example/t?key=abc, '{\"q\": {texts}}', true",
        "https://mt.example/t, '{\"q\": {texts}, \"api_key\": \"abc\"}', true",
    )
    fun `a custom service charges when its address or request carries a credential`(
        address: String,
        template: String,
        charges: Boolean,
    ) = runTest(AGREED) {
        preferences.customHttpUrl().set(address)
        preferences.customHttpTemplate().set(template)

        CustomHttpEngine(http(), preferences).chargesPerUse shouldBe charges
    }

    // A key the rule cannot see, in a path: the user's own switch says the service charges
    @ParameterizedTest(name = "{0} switched to charging {1}: charges {2}")
    @CsvSource(
        "Custom HTTP, false, false",
        "Custom HTTP, true, true",
        "AI under Other, false, false",
        "AI under Other, true, true",
    )
    fun `a service the user says charges is asked before it is paid, though no credential shows`(
        engine: String,
        switchedOn: Boolean,
        charges: Boolean,
    ) = runTest {
        preferences.customHttpUrl().set("https://mt.example/key/abc/translate")
        preferences.customHttpCharges().set(switchedOn)
        preferences.aiPreset().set(AiPreset.CUSTOM.name)
        preferences.aiCharges(AiPreset.CUSTOM.name).set(switchedOn)
        val built = mapOf<String, () -> TranslationEngine>(
            "Custom HTTP" to { CustomHttpEngine(http(), preferences) },
            "AI under Other" to { AiEngine(mockk(relaxed = true), preferences) },
        ).getValue(engine)

        built().chargesPerUse shouldBe charges
    }

    // Each engine set up with one account, then another: a tap on the first agrees to nothing on the second
    @ParameterizedTest(name = "{0}")
    @ValueSource(
        strings = ["Claude", "DeepL", "Google Cloud", "LibreTranslate", "Custom HTTP key", "Custom HTTP header", "AI"],
    )
    fun `a new account on any engine is a new payee, so a tap on the old one agrees to nothing on it`(engine: String) =
        runTest {
            val account = mapOf<String, (String) -> TranslationEngine>(
                "Claude" to {
                    preferences.claudeApiKey().set(it)
                    ClaudeEngine(http(), preferences)
                },
                "DeepL" to {
                    preferences.deepLApiKey().set(it)
                    DeepLEngine(http(), preferences)
                },
                "Google Cloud" to {
                    preferences.googleApiKey().set(it)
                    GoogleCloudEngine(http(), preferences)
                },
                "LibreTranslate" to
                    {
                        preferences.libreTranslateApiKey().set(it)
                        LibreTranslateEngine(http(), preferences)
                    },
                "Custom HTTP key" to {
                    preferences.customHttpApiKey().set(it)
                    CustomHttpEngine(http(), preferences)
                },
                "Custom HTTP header" to {
                    preferences.customHttpHeaders().set("X-Api-Key: $it")
                    CustomHttpEngine(http(), preferences)
                },
                "AI" to {
                    preferences.aiApiKey(AiPreset.OPENAI.name).set(it)
                    AiEngine(mockk(relaxed = true), preferences)
                },
            ).getValue(engine)
            val first = Spending.payee(account("sk-a"))

            Spending.payee(account("sk-b")) shouldNotBe first
        }

    @ParameterizedTest(name = "key \"{0}\": charges {1}")
    @CsvSource("'', false", "abc, true")
    fun `a LibreTranslate server charges once a key is set for it`(key: String, charges: Boolean) = runTest(AGREED) {
        preferences.libreTranslateApiKey().set(key)

        LibreTranslateEngine(http(), preferences).chargesPerUse shouldBe charges
    }

    @ParameterizedTest(name = "{0} at \"{1}\": set up {2}")
    @CsvSource(
        "Custom HTTP, https://mt.example/api, true",
        "Custom HTTP, mt.example/api, false",
        "Custom HTTP, '', false",
        "LibreTranslate, http://localhost:5000, true",
        "LibreTranslate, localhost:5000, false",
        "AI under Other, http://localhost:1234/v1, true",
        "AI under Other, localhost:1234/v1, false",
    )
    fun `an engine whose address cannot be sent to is not set up`(engine: String, address: String, setUp: Boolean) =
        runTest(AGREED) {
            preferences.customHttpUrl().set(address)
            preferences.libreTranslateUrl().set(address)
            preferences.aiPreset().set(AiPreset.CUSTOM.name)
            preferences.aiBaseUrl(AiPreset.CUSTOM.name).set(address)
            preferences.aiModel(AiPreset.CUSTOM.name).set("model")
            val built = mapOf(
                "Custom HTTP" to { CustomHttpEngine(http(), preferences) },
                "LibreTranslate" to { LibreTranslateEngine(http(), preferences) },
                "AI under Other" to { AiEngine(mockk(relaxed = true), preferences) },
            ).getValue(engine)()

            built.isConfigured() shouldBe setUp
        }

    @ParameterizedTest(name = "{0}, {1} in the address, {2} in the request: {3} requests for two texts")
    @CsvSource(
        "POST, text, texts, 1",
        "POST, texts, text, 2",
        "GET, texts, texts, 1",
        "GET, text, texts, 2",
    )
    fun `a custom service batches only where the request it sends carries every text`(
        method: String,
        inAddress: String,
        inRequest: String,
        requests: Int,
    ) = runTest(AGREED) {
        preferences.customHttpMethod().set(method)
        preferences.customHttpUrl().set("https://mt.example/t?q={$inAddress}")
        preferences.customHttpTemplate().set("""{"q": {$inRequest}}""")
        preferences.customHttpPath().set("result")
        answers += mapOf(
            1 to listOf(200 to """{"result":["A","B"]}"""),
            2 to listOf(200 to """{"result":["A"]}""", 200 to """{"result":["B"]}"""),
        ).getValue(requests)

        val result = CustomHttpEngine(http(), preferences).asked(request("가", "나"))

        (result to sent.size) shouldBe (TranslationResult.Success(listOf("A", "B")) to requests)
    }

    @Test
    fun `a custom service asked by GET gets one text in its address and may answer a bare string`() = runTest(AGREED) {
        preferences.customHttpUrl().set("https://mt.example/t?q={text}&sl={source}")
        preferences.customHttpMethod().set("GET")
        preferences.customHttpPath().set("result[0]")
        answers += 200 to """{"result":["Hello world"]}"""

        val result = CustomHttpEngine(http(), preferences).asked(request("안녕 세상"))

        result shouldBe TranslationResult.Success(listOf("Hello world"))
        sent.single().url.queryParameter("q") shouldBe "안녕 세상"
    }

    // Each server's own refusal, as measured: LM Studio, Ollama, and vLLM 0.10.1, which takes no effort of none
    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"error": {"message": "Invalid 'reasoning_effort' value: 'none'. Supported values: low, medium, high"}}""",
            """{"error": {"message": "invalid reasoning value: \"none\" (must be \"low\", \"medium\" or \"high\")"}}""",
            """{"error": {"message": "[{'type': 'literal_error', 'loc': ('body', 'reasoning_effort')}]"}}""",
        ],
    )
    fun `a server that refuses the reasoning effort is asked by the chat template's switch, then never sent it`(
        refusal: String,
    ) = runTest(AGREED) {
        localQwen()
        answers += 400 to refusal
        repeat(2) { answers += 200 to """{"choices":[{"message":{"content":"seen"}}]}""" }
        val engine = AiEngine(http(), preferences)

        engine.askAboutImage(byteArrayOf(1), "What is here?")
        engine.askAboutImage(byteArrayOf(1), "What is here?")

        sent.map { thinkingFieldsOf(it) } shouldBe listOf(
            """reasoning_effort="none"""",
            """chat_template_kwargs={"enable_thinking":false}""",
            """chat_template_kwargs={"enable_thinking":false}""",
        )
    }

    @Test
    fun `a refusal of one effort leaves another asked for`() = runTest(AGREED) {
        localQwen()
        preferences.aiThinking(AiPreset.CUSTOM.name).set(TranslationPreferences.THINKING_OFF)
        answers += 400 to """{"error": {"message": "Invalid 'reasoning_effort' value: 'none'"}}"""
        repeat(2) { answers += 200 to """{"choices":[{"message":{"content":"seen"}}]}""" }
        val engine = AiEngine(http(), preferences)

        engine.askAboutImage(byteArrayOf(1), "?")
        preferences.aiThinking(AiPreset.CUSTOM.name).set(TranslationPreferences.THINKING_ON)
        engine.askAboutImage(byteArrayOf(1), "?")

        thinkingFieldsOf(sent.last()) shouldBe """reasoning_effort="high""""
    }

    @ParameterizedTest(name = "{0}, thinking {1} -> {2}")
    @CsvSource(
        "qwen/qwen4-35b-a3b, auto, ':thinking-none'",
        "qwen/qwen4-35b-a3b, on, ':thinking-high'",
        "google/gemma-4-26b-a4b, auto, ''",
    )
    fun `the thinking asked for is part of the engine's identity, so changing it plans anew`(
        model: String,
        thinking: String,
        suffix: String,
    ) {
        localQwen()
        preferences.aiModel(AiPreset.CUSTOM.name).set(model)
        preferences.aiThinking(AiPreset.CUSTOM.name).set(thinking)

        AiEngine(mockk(relaxed = true), preferences).cacheKey shouldBe
            "${AiEngine.ID}:http://host:1234/v1:$model$suffix"
    }

    // A question about an image goes out at most twice: a cut-off answer is the caller's to ask again (ImageAnswers)
    @Test
    fun `an image answer cut off at its cap fails as cut off, not sent again by the engine`() = runTest(AGREED) {
        preferences.aiPreset().set(AiPreset.OLLAMA.name)
        answers += 200 to """{"choices":[{"message":{"content":"{\"tr"},"finish_reason":"length"}]}"""
        answers += 200 to chat("seen")

        val failure = runCatching { AiEngine(http(), preferences).askAboutImage(byteArrayOf(1), "?") }.exceptionOrNull()

        (failure as TranslationFailure).code shouldBe TranslationResult.ErrorCode.CUT_OFF
        sent.size shouldBe 1
    }

    // Claude ends an answer at the cap in other words than an OpenAI-compatible server
    @ParameterizedTest
    @ValueSource(strings = ["max_tokens", "model_context_window_exceeded"])
    fun `a Claude image answer cut off at its cap fails as cut off, whatever it holds`(reason: String) =
        runTest(AGREED) {
            preferences.claudeApiKey().set("k")
            answers += 200 to claude("""[{"box": [1, 1, 9, 9], "text": "x"}, {"box": [""").replace("end_turn", reason)

            val failure =
                runCatching { ClaudeEngine(http(), preferences).askAboutImage(byteArrayOf(1), "?") }.exceptionOrNull()

            (failure as? TranslationFailure)?.code shouldBe TranslationResult.ErrorCode.CUT_OFF
            sent.size shouldBe 1
        }

    @Test
    fun `a refusal that is not about the reasoning effort fails the request, asked once`() = runTest(AGREED) {
        localQwen()
        answers += 400 to """{"error": {"message": "Model not found"}}"""

        val failure = runCatching { AiEngine(http(), preferences).askAboutImage(byteArrayOf(1), "?") }.exceptionOrNull()

        (failure as TranslationFailure).message shouldBe "HTTP 400: Model not found"
        sent.size shouldBe 1
    }

    private fun localQwen() {
        preferences.aiPreset().set(AiPreset.CUSTOM.name)
        preferences.aiBaseUrl(AiPreset.CUSTOM.name).set("http://host:1234/v1")
        preferences.aiModel(AiPreset.CUSTOM.name).set("qwen/qwen4-35b-a3b")
    }

    private fun thinkingFieldsOf(request: Request) = engineJson.parseToJsonElement(request.text()).jsonObject
        .filterKeys { it == "reasoning_effort" || it == "chat_template_kwargs" }
        .entries.joinToString { (key, value) -> "$key=$value" }

    @Test
    fun `an AI server is asked about an image as a data URL beside the prompt, and its text answered back`() = runTest(
        AGREED,
    ) {
        preferences.aiPreset().set(AiPreset.CUSTOM.name)
        preferences.aiBaseUrl(AiPreset.CUSTOM.name).set("http://host:1234/v1")
        preferences.aiModel(AiPreset.CUSTOM.name).set("qwen3-vl")
        answers += 200 to """{"choices":[{"message":{"content":"seen"}}]}"""

        val answer = AiEngine(http(), preferences).askAboutImage(byteArrayOf(1, 2, 3), "What is here?")

        val body = engineJson.parseToJsonElement(sent.single().text()).jsonObject
        val content = body["messages"]!!.jsonArray.single().jsonObject["content"]!!.jsonArray
        answer shouldBe "seen"
        body["model"]!!.jsonPrimitive.content shouldBe "qwen3-vl"
        content.map { it.jsonObject["type"]!!.jsonPrimitive.content } shouldBe listOf("image_url", "text")
        content[0].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content shouldBe
            "data:image/jpeg;base64,AQID"
    }

    @Test
    fun `Claude is asked about an image as a base64 block beside the prompt, and its text answered back`() = runTest(
        AGREED,
    ) {
        preferences.claudeApiKey().set("ck")
        answers += 200 to claude("seen")

        val answer = ClaudeEngine(http(), preferences).askAboutImage(byteArrayOf(1, 2, 3), "What is here?")

        val content = engineJson.parseToJsonElement(sent.single().text()).jsonObject["messages"]!!.jsonArray
            .single().jsonObject["content"]!!.jsonArray
        answer shouldBe "seen"
        sent.single().text() shouldNotContain "fallbacks"
        content.map { it.jsonObject["type"]!!.jsonPrimitive.content } shouldBe listOf("image", "text")
        content[0].jsonObject["source"]!!.jsonObject["data"]!!.jsonPrimitive.content shouldBe "AQID"
    }

    @Test
    fun `an AI server's models are asked of its own address with its own key`() = runTest {
        preferences.aiPreset().set(AiPreset.CUSTOM.name)
        preferences.aiBaseUrl(AiPreset.CUSTOM.name).set("http://host:1234/v1/")
        preferences.aiApiKey(AiPreset.CUSTOM.name).set("lk")
        answers += 200 to """{"data":[{"id":"qwen"},{"id":"gemma"},{"object":"model"}]}"""

        val models = AiEngine(http(), preferences).models()

        val call = sent.single()
        models.map { it.id } shouldBe listOf("gemma", "qwen")
        (call.url.toString() to call.header("Authorization")) shouldBe ("http://host:1234/v1/models" to "Bearer lk")
    }

    @Test
    fun `a refusal from Claude fails the batch, with no other model asked to answer under its key`() = runTest(AGREED) {
        preferences.claudeApiKey().set("ck")
        answers += 200 to """{"stop_reason":"refusal","content":[]}"""

        val result = ClaudeEngine(http(), preferences).asked(request("가", "나"))

        (result as TranslationResult.Error).code shouldBe TranslationResult.ErrorCode.DECLINED
        sent.size shouldBe 1
        sent.single().text() shouldNotContain "fallbacks"
        sent.single().header("anthropic-beta") shouldBe null
    }

    @Test
    fun `DeepL sends the tags as XML and reads entities back once`() = runTest(AGREED) {
        preferences.deepLApiKey().set("k:fx")
        answers +=
            200 to
            """{"translations":[{"text":"He took <b1>the sword</b1> &amp; ran","detected_source_language":"KO"}]}"""

        val result = DeepLEngine(http(), preferences).asked(request("그는 <b1>검</b1> & 뛰었다"))

        result shouldBe TranslationResult.Success(listOf("He took <b1>the sword</b1> & ran"))
        sent.single().url.toString() shouldBe "https://api-free.deepl.com/v2/translate"
        sent.single().header("Authorization") shouldBe "DeepL-Auth-Key k:fx"
        val form = sent.single().body as FormBody
        (0 until form.size).map { form.name(it) to form.value(it) } shouldBe listOf(
            "text" to "그는 <b1>검</b1> &amp; 뛰었다",
            "target_lang" to "EN-US",
            "source_lang" to "KO",
            "tag_handling" to "xml",
        )
    }

    @Test
    fun `Google Cloud sends the tags as spans in HTML and reads them back`() = runTest(AGREED) {
        preferences.googleApiKey().set("key")
        answers +=
            200 to
            """{"data":{"translations":[{"translatedText":"<span data-t=\"i1\">truly a <span data-t=\"b2\">fool</span></span> &lt;3"}]}}"""

        val result = GoogleCloudEngine(http(), preferences).asked(request("<i1>정말 <b2>바보</b2></i1> <3"))

        result shouldBe TranslationResult.Success(listOf("<i1>truly a <b2>fool</b2></i1> <3"))
        (sent.single().header(GoogleCloudEngine.KEY_HEADER) to sent.single().url.query) shouldBe ("key" to null)
        sent.single().text() shouldBe
            """{"q":["<span data-t=\"i1\">정말 <span data-t=\"b2\">바보</span></span> &lt;3"],"target":"en","source":"ko","format":"html"}"""
    }

    @Test
    fun `LibreTranslate reads one text answered as a string`() = runTest(AGREED) {
        preferences.libreTranslateApiKey().set("lk")
        answers += 200 to """{"translatedText":"Hello"}"""

        val result = LibreTranslateEngine(http(), preferences).asked(request("안녕"))

        result shouldBe TranslationResult.Success(listOf("Hello"))
        sent.single().text() shouldBe """{"q":["안녕"],"source":"ko","target":"en","format":"html","api_key":"lk"}"""
    }

    // A refused field, or a cap above the model's own limit, fails every request, so only one known to be taken is sent
    @ParameterizedTest(name = "{0}, model {1}: {2} {3}")
    @CsvSource(
        nullValues = ["null"],
        value = [
            "OPENAI, gpt-5.4-mini, max_completion_tokens, 16000",
            "DEEPSEEK, deepseek-chat, max_tokens, 8192",
            "OPENROUTER, openai/gpt-5.4-mini, null, null",
            "GEMINI, gemini-flash-latest, max_tokens, 16000",
            "CUSTOM, m, null, null",
            "OPENAI, qwen3-32b, max_tokens, 8192",
        ],
    )
    fun `an AI answer is capped where its server takes the field and the limit, or not at all`(
        preset: AiPreset,
        model: String,
        field: String?,
        cap: Int?,
    ) = runTest(AGREED) {
        preferences.aiPreset().set(preset.name)
        preferences.aiBaseUrl(preset.name).set("http://host/v1")
        preferences.aiApiKey(preset.name).set("k")
        preferences.aiModel(preset.name).set(model)
        answers += 200 to chat("""{"translations":["A"]}""")

        val _ = AiEngine(http(), preferences).asked(request("가"))

        val body = engineJson.parseToJsonElement(sent.single().text()).jsonObject
        body.filterKeys { it.startsWith("max_") }.mapValues { it.value.jsonPrimitive.content.toInt() } shouldBe
            listOfNotNull(field?.let { it to cap!! }).toMap()
    }

    @Test
    fun `the AI engine sends each unit under its id, under the contract`() = runTest(AGREED) {
        preferences.aiPreset().set(AiPreset.CUSTOM.name)
        preferences.aiBaseUrl(AiPreset.CUSTOM.name).set("http://host:1234/v1/")
        preferences.aiModel(AiPreset.CUSTOM.name).set("m")
        answers += 200 to chat("""{"translations":["A","B"]}""")

        AiEngine(http(), preferences).asked(request("가", "나").copy(context = listOf(ContextUnit("앞"))))

        val body = sent.single().text()
        sent.single().url.toString() shouldBe "http://host:1234/v1/chat/completions"
        body shouldContain AiContract.CONTRACT.trim().lines().first().replace("\"", "\\\"")
        body shouldContain """{"role":"user","content":"${AiContract.CONTEXT_LEAD.replace("\n", "\\n")}앞"}"""
        body shouldContain """{"role":"user","content":"Translate each string from Korean to English:\n""" +
            """{\"1\":\"가\",\"2\":\"나\"}"}"""
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["AI", "Claude"])
    fun `a line of speech goes out without its marks and its answer comes back with them`(engine: String) =
        runTest(AGREED) {
            preferences.aiPreset().set(AiPreset.OLLAMA.name)
            preferences.claudeApiKey().set("ck")
            val answer = """{"translations":{"1":"Yes.","2":"He nodded."}}"""
            answers += 200 to if (engine == "AI") chat(answer) else claude(answer)

            val result = (if (engine == "AI") AiEngine(http(), preferences) else ClaudeEngine(http(), preferences))
                .asked(request("“Yes.”", "He nod.").copy(from = "en"))

            result shouldBe TranslationResult.Success(listOf("“Yes.”", "He nodded."))
            sent.single().text() shouldContain """{\"1\":\"Yes.\",\"2\":\"He nod.\"}"""
        }

    @Test
    fun `a key saved for one AI provider is never sent to another`() = runTest(AGREED) {
        preferences.aiApiKey(AiPreset.OPENAI.name).set("sk-openai")
        preferences.aiPreset().set(AiPreset.CUSTOM.name)
        preferences.aiBaseUrl(AiPreset.CUSTOM.name).set("http://host:1234/v1/")
        preferences.aiModel(AiPreset.CUSTOM.name).set("m")
        answers += 200 to chat("""{"translations":["A"]}""")

        AiEngine(http(), preferences).asked(request("가"))

        sent.single().header("Authorization") shouldBe null
    }

    @Test
    fun `a LibreTranslate server's answers are kept apart from another server's`() = runTest(AGREED) {
        val engine = LibreTranslateEngine(http(), preferences)
        preferences.libreTranslateUrl().set("https://one.example/translate")
        val one = engine.cacheKey

        preferences.libreTranslateUrl().set("https://two.example/translate")

        engine.cacheKey shouldNotBe one
    }

    @Test
    fun `the AI engine reads an answer behind a reasoning block, a fence and text parts`() = runTest(AGREED) {
        preferences.aiPreset().set(AiPreset.OLLAMA.name)
        val content = "<think>{no}</think>```json\\n{\\\"translations\\\":[\\\"He <b1>left</b1>.\\\"]}\\n```"
        answers += 200 to """{"choices":[{"message":{"content":[{"type":"text","text":"$content"}]}}]}"""

        AiEngine(http(), preferences).asked(request("그는 <b1>떠났다</b1>.")) shouldBe
            TranslationResult.Success(listOf("He <b1>left</b1>."))
    }

    @Test
    fun `the AI engine keeps a name only if sent, of two characters, first spelling winning`() = runTest(AGREED) {
        preferences.aiPreset().set(AiPreset.OLLAMA.name)
        answers += 200 to chat(
            """{"translations":["Leon left."],"names":[
            {"source":"레온","target":"Leon","kind":"character"},
            {"source":"레온","target":"Reon","kind":"character"},
            {"source":"성","target":"Castle","kind":"place"},
            {"source":"미라","target":"Mira","kind":"character"}]}""",
        )

        val result = AiEngine(http(), preferences).asked(request("레온은 성을 떠났다.").copy(learnNames = true))

        (result as TranslationResult.Success).names shouldBe listOf(LearnedName("레온", "Leon", "character"))
    }

    @Test
    fun `a malformed names list costs the names, never the translations`() = runTest(AGREED) {
        preferences.aiPreset().set(AiPreset.OLLAMA.name)
        answers += 200 to chat("""{"translations":["A"],"names":"none"}""")

        AiEngine(http(), preferences).asked(request("가")) shouldBe TranslationResult.Success(listOf("A"))
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(
        strings = [
            "{\"translations\":[\"A B\"]}",
            "Sure! Here is the translation: A B",
            "{\"names\":[]}",
            // Numbered from 0: an id never sent
            "{\"translations\":{\"0\":\"A\",\"1\":\"B\"}}",
        ],
    )
    fun `a batch answered with the wrong count or unreadably is sent again a unit at a time`(
        first: String,
    ) = runTest(AGREED) {
        preferences.aiPreset().set(AiPreset.OLLAMA.name)
        answers += 200 to chat(first)
        answers += 200 to chat("""{"translations":["A"]}""")
        answers += 200 to chat("""{"translations":["B"]}""")

        val result = AiEngine(http(), preferences).asked(request("가", "나"))

        (result to sent.size) shouldBe (TranslationResult.Success(listOf("A", "B")) to 3)
    }

    // Each API names a request's tokens its own way: OpenAI's prompt and completion, Claude's input and output
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["AI", "Claude"])
    fun `the tokens an engine reports are counted toward the chapter it answered`(engine: String) = runTest(AGREED) {
        preferences.aiPreset().set(AiPreset.OLLAMA.name)
        preferences.claudeApiKey().set("ck")
        answers += 200 to when (engine) {
            "AI" ->
                """{"choices":[{"message":{"content":"{\"translations\":[\"A\"]}"}}],""" +
                    """"usage":{"prompt_tokens":120,"completion_tokens":30}}"""
            else -> claude("""{"translations":["A"]}""").dropLast(1) +
                ""","usage":{"input_tokens":120,"output_tokens":30}}"""
        }
        val asking = if (engine == "AI") AiEngine(http(), preferences) else ClaudeEngine(http(), preferences)
        val chapter = ChapterKey(StoredType.NOVELS, 1)
        val paid = PaidRequests()

        val _ = paid.texts(
            asking,
            listOf(Ask("가", "가")),
            { TranslationRequest(it, "ko", "en") },
            { emptyMap() },
            { _, answer -> answer },
            { true },
            chapter = chapter,
        )

        paid.spend.value.getValue(chapter).let { it.promptTokens to it.answerTokens } shouldBe (120L to 30L)
    }

    // A model merging the first two units answers under the first id alone; the unit it left out is asked again alone
    // on a free engine, never on one that charges, and every other unit is kept either way
    @ParameterizedTest(name = "{0}, {2}")
    @CsvSource(
        delimiter = '|',
        value = [
            "OLLAMA | '' | {\"translations\":{\"1\":\"A B\",\"3\":\"C\"}} | X | 2",
            "OPENAI | sk | {\"translations\":{\"1\":\"A B\",\"3\":\"C\"}} | '' | 1",
            "OLLAMA | '' | {\"1\":\"A B\",\"3\":\"C\"} | X | 2",
            "OLLAMA | '' | {\"translations\":[\"A B\",null,\"C\"]} | X | 2",
        ],
    )
    fun `a batch answered with a unit missing keeps every unit answered and asks only that one again`(
        preset: AiPreset,
        key: String,
        answer: String,
        second: String,
        requests: Int,
    ) = runTest(AGREED) {
        preferences.aiPreset().set(preset.name)
        preferences.aiApiKey(preset.name).set(key)
        answers += 200 to chat(answer)
        repeat(3) { answers += 200 to chat("""{"translations":["X"]}""") }

        val result = AiEngine(http(), preferences).asked(request("가", "나", "다"))

        (result as TranslationResult.Success).texts shouldBe listOf("A B", second.ifEmpty { null }, "C")
        sent.size shouldBe requests
    }

    // The cap's own retry is the one re-ask: a batch cut off is not sent whole again, its units go alone
    @Test
    fun `a batch cut off at its cap is not sent whole again, each unit asked again alone`() = runTest(AGREED) {
        preferences.aiPreset().set(AiPreset.OLLAMA.name)
        answers += 200 to """{"choices":[{"message":{"content":"{\"tr"},"finish_reason":"length"}]}"""
        repeat(4) { answers += 200 to chat("""{"translations":["A"]}""") }

        val result = AiEngine(http(), preferences).asked(request("가", "나"))

        (result as TranslationResult.Success).texts shouldBe listOf("A", "A")
        sent.count { it.text().contains("가") && it.text().contains("나") } shouldBe 1
    }

    // A runaway answer costs a full cap, so on an engine that charges the lines it gave whole are kept and the chunks
    // after it wait for a tap; one only misquoted costs what any answer does, so they go on. Neither is asked again
    @ParameterizedTest(name = "{0}, {1}")
    @CsvSource(
        "AI, length, 1",
        "Claude, max_tokens, 1",
        "Claude, model_context_window_exceeded, 1",
        "AI, stop, 2",
        "Claude, end_turn, 2",
    )
    fun `an engine that charges keeps a broken answer's whole lines and stops only where it was cut off`(
        engine: String,
        finish: String,
        requests: Int,
    ) = runTest(AGREED) {
        val asking = charging(engine)
        answers += 200 to finished(engine, """{"translations": {"1": "A", "2": "B", "3": "C an""", finish)
        answers += 200 to finished(engine, """{"translations": {"1": "Z"}}""", "")

        val (texts, end) = asking.kept(request(*Array(asking.batchCount + 1) { "가$it" }))

        texts.take(3) shouldBe listOf("A", "B", null)
        (sent.size to (end as? Asked.End.Failed)?.error?.code) shouldBe
            (requests to TranslationResult.ErrorCode.CUT_OFF.takeIf { requests == 1 })
    }

    // A complete draft reads as the answer, so a cut one is read only where the answer itself opens it
    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(
        delimiter = '|',
        value = [
            "AI | <think>Draft: {\"translations\": {\"1\": \"a\", \"2\": \"b\"}} Hmm, 2 is wrong",
            "AI | Draft: {\"translations\": {\"1\": \"a\", \"2\": \"b\"}} Hmm, 2 is wrong",
            "Claude | Draft: {\"translations\": {\"1\": \"a\", \"2\": \"b\"}} Hmm, 2 is wrong",
            "AI | {\"translations\": {\"1\": \"a\"}} No: {\"translations\": {\"1\": \"b\", \"2\": \"c",
        ],
    )
    fun `a draft in an answer cut off before it gave any is not kept`(engine: String, cut: String) = runTest(AGREED) {
        answers += 200 to finished(engine, cut, if (engine == "AI") "length" else "max_tokens")

        val result = charging(engine).asked(request("가", "나"))

        result shouldBe
            TranslationResult.Error("The answer was cut off at its length cap", TranslationResult.ErrorCode.CUT_OFF)
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["length", "stop"])
    fun `on a free engine a broken answer's missing lines are asked again one at a time`(finish: String) =
        runTest(AGREED) {
            preferences.aiPreset().set(AiPreset.OLLAMA.name)
            answers += 200 to finished("AI", """{"translations": {"1": "A", "2": "B”, "3": "C”, "4": "D"}""", finish)
            answers += 200 to chat("""{"translations":["B"]}""")
            answers += 200 to chat("""{"translations":["C"]}""")

            val (texts, end) = AiEngine(http(), preferences).kept(request("가", "나", "다", "라"))

            (texts to end) shouldBe (listOf("A", "B", "C", "D") to null)
            sent.size shouldBe 3
        }

    private fun TestScope.charging(engine: String): TranslationEngine {
        preferences.aiPreset().set(AiPreset.OPENAI.name)
        preferences.aiApiKey(AiPreset.OPENAI.name).set("sk")
        preferences.claudeApiKey().set("ck")
        return if (engine == "AI") AiEngine(http(), preferences) else ClaudeEngine(http(), preferences)
    }

    // An answer whose model stopped for [reason], blank for its usual one
    private fun finished(engine: String, text: String, reason: String) = when {
        reason.isEmpty() -> if (engine == "AI") chat(text) else claude(text)
        engine == "AI" -> chat(text).replace("}}]}", """},"finish_reason":"$reason"}]}""")
        else -> claude(text).replace("end_turn", reason)
    }

    // The settings' test shows this reason, which says more than the broken JSON the cut left
    @Test
    fun `an answer cut off before any line is whole fails as cut off`() = runTest(AGREED) {
        preferences.aiPreset().set(AiPreset.OPENAI.name)
        preferences.aiApiKey(AiPreset.OPENAI.name).set("sk")
        answers += 200 to """{"choices":[{"message":{"content":"{\"tr"},"finish_reason":"length"}]}"""

        val result = AiEngine(http(), preferences).asked(request("가")) as TranslationResult.Error

        (result.code to result.message) shouldBe
            (TranslationResult.ErrorCode.CUT_OFF to "The answer was cut off at its length cap")
    }

    // Google Free and a custom service join the texts and read them back by position, so a wrong count says nothing
    // about which text each line answers
    @Test
    fun `free Google answering a batch with the wrong count is asked again a text at a time`() = runTest(AGREED) {
        answers += 200 to """[[["One. Two.","하나.\n둘.",null,null,10]],null,"ko",null]"""
        answers += 200 to """[[["One.","하나.",null,null,10]],null,"ko",null]"""
        answers += 200 to """[[["Two.","둘.",null,null,10]],null,"ko",null]"""

        val result = GoogleFreeEngine(http()).asked(request("하나.", "둘."))

        (result to sent.size) shouldBe (TranslationResult.Success(listOf("One.", "Two.")) to 3)
    }

    @Test
    fun `a custom service answering a batch with the wrong count is asked again a text at a time`() = runTest(AGREED) {
        preferences.customHttpUrl().set("https://mt.example/api")
        preferences.customHttpTemplate().set("""{"q": {texts}, "to": "{target}"}""")
        preferences.customHttpPath().set("data.items")
        answers += 200 to """{"data":{"items":[{"text":"A B"}]}}"""
        answers += 200 to """{"data":{"items":[{"text":"A"}]}}"""
        answers += 200 to """{"data":{"items":[{"text":"B"}]}}"""

        val result = CustomHttpEngine(http(), preferences).asked(request("가", "나"))

        (result to sent.size) shouldBe (TranslationResult.Success(listOf("A", "B")) to 3)
    }

    @Test
    fun `on an engine that charges, a batch answered unreadably fails rather than being sent again`() = runTest(
        AGREED,
    ) {
        preferences.aiPreset().set(AiPreset.OPENAI.name)
        preferences.aiApiKey(AiPreset.OPENAI.name).set("sk")
        answers += 200 to chat("{\"names\":[]}")

        val result = AiEngine(http(), preferences).asked(request("가", "나"))

        ((result as TranslationResult.Error).code to sent.size) shouldBe (TranslationResult.ErrorCode.BAD_ANSWER to 1)
    }

    @ParameterizedTest(name = "{0}, {1}")
    @CsvSource(
        delimiter = '|',
        value = [
            "OPENAI | a refusal | {\"choices\":[{\"message\":{\"content\":null,\"refusal\":\"I cannot help\"}}]}",
            "OLLAMA | a refusal | {\"choices\":[{\"message\":{\"content\":null,\"refusal\":\"I cannot help\"}}]}",
            "OPENAI | a content filter | {\"choices\":[{\"finish_reason\":\"content_filter\",\"message\":{\"content\":\"\"}}]}",
        ],
    )
    fun `an AI model declining fails the batch as declined, sent nowhere again`(
        preset: AiPreset,
        case: String,
        answer: String,
    ) = runTest(AGREED) {
        preferences.aiPreset().set(preset.name)
        preferences.aiApiKey(preset.name).set("k")
        answers += 200 to answer

        val result = AiEngine(http(), preferences).asked(request("가", "나"))

        ((result as TranslationResult.Error).code to sent.size) shouldBe (TranslationResult.ErrorCode.DECLINED to 1)
    }

    // Two texts too long to share a batch, so each is a request of its own
    private val twoBatches = request("가".repeat(4_000), "나".repeat(4_000))

    @Test
    fun `a batch the engine refuses keeps the batches answered before it`() = runTest(AGREED) {
        preferences.aiPreset().set(AiPreset.OLLAMA.name)
        answers += 200 to chat("""{"translations":["A"]}""")
        answers += 401 to "{}"

        val (texts, end) = AiEngine(http(), preferences).kept(twoBatches)

        (texts to (end as Asked.End.Failed).error.code) shouldBe
            (listOf("A", null) to TranslationResult.ErrorCode.API_KEY_INVALID)
    }

    @Test
    fun `nobody wanting the rest sends no further batch, keeping those answered`() = runTest(AGREED) {
        preferences.aiPreset().set(AiPreset.OLLAMA.name)
        answers += 200 to chat("""{"translations":["A"]}""")
        val engine = AiEngine(http(), preferences)

        val kept = withContext(SpendGate({ sent.isEmpty() }) { true }) { engine.kept(twoBatches) }

        (kept to sent.size) shouldBe ((listOf("A", null) to Asked.End.Stopped(notAgreed = false)) to 1)
    }

    @Test
    fun `an engine with no key answers that it is not set up and sends nothing`() = runTest(AGREED) {
        val result = DeepLEngine(http(), preferences).asked(request("가"))

        ((result as TranslationResult.Error).code to sent.size) shouldBe
            (TranslationResult.ErrorCode.API_KEY_MISSING to 0)
    }

    @Test
    fun `a server error is retried, then succeeds`() = runTest(AGREED) {
        preferences.libreTranslateApiKey().set("")
        answers += 503 to "busy"
        answers += 429 to "slow down"
        answers += 200 to """{"translatedText":["A"]}"""

        LibreTranslateEngine(http(), preferences).asked(request("가")) shouldBe
            TranslationResult.Success(listOf("A"))
    }

    @Test
    fun `a server error past the retries is reported, after three tries`() = runTest(AGREED) {
        repeat(3) { answers += 503 to "busy" }

        val result = LibreTranslateEngine(http(), preferences).asked(request("가"))

        ((result as TranslationResult.Error).code to sent.size) shouldBe
            (TranslationResult.ErrorCode.SERVICE_UNAVAILABLE to TranslationHttp.RETRIES + 1)
    }

    @Test
    fun `a refused key is reported at once, never retried`() = runTest(AGREED) {
        preferences.googleApiKey().set("bad")
        answers += 403 to "denied"

        val result = GoogleCloudEngine(http(), preferences).asked(request("가"))

        ((result as TranslationResult.Error).code to sent.size) shouldBe
            (TranslationResult.ErrorCode.API_KEY_INVALID to 1)
    }

    @Test
    fun `a request waits for its answer as long as the setting says, read as each one is sent`() = runTest(AGREED) {
        var limit = 45.seconds
        val http = TranslationHttp(client, { Duration.ZERO }, testScheduler.timeSource, timeout = { limit })
        preferences.libreTranslateUrl().set("https://lt.example/translate")
        answers += 200 to """{"translatedText":"a"}"""
        answers += 200 to """{"translatedText":"b"}"""

        val _ = LibreTranslateEngine(http, preferences).asked(request("가"))
        limit = 90.seconds
        val _ = LibreTranslateEngine(http, preferences).asked(request("나"))

        readTimeouts shouldBe listOf(45_000, 90_000)
    }

    @Test
    fun `two requests to one engine are spaced by the delay`() = runTest(AGREED) {
        answers += 200 to """{"translatedText":["A"]}"""
        answers += 200 to """{"translatedText":["B"]}"""
        val engine = LibreTranslateEngine(http(spacing = 500.milliseconds), preferences)

        engine.asked(request("가"))
        val first = testScheduler.currentTime
        engine.asked(request("나"))

        testScheduler.currentTime - first shouldBe 500L
    }

    @Test
    fun `texts are batched by count and by size`() {
        TranslationHttp.batches(listOf("aa", "bb", "cc", "dddddd", "e"), maxCount = 2, maxChars = 6) shouldBe
            listOf(listOf("aa", "bb"), listOf("cc"), listOf("dddddd"), listOf("e"))
    }

    private fun chat(content: String) =
        """{"choices":[{"message":{"content":${JsonPrimitive(content)}}}]}"""

    private companion object {
        // A test asks each engine as a tap would, agreed to pay it
        val AGREED = SpendGate({ true }) { true }
    }
}
