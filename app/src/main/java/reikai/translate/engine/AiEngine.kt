// Ported from Tsundoku (tsundoku d73638cd0, Apache-2.0): its OpenAI, DeepSeek, NVIDIA NIM and Ollama engines, near
// copies of one request, folded into one OpenAI-compatible engine with a preset per provider; its default prompt
// is TranslationPromptDefaults'. A batch is one request here, where Tsundoku sent one per text.
package reikai.translate.engine

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.RequestBody.Companion.toRequestBody
import reikai.domain.translate.TranslationPreferences
import reikai.translate.engine.TranslationResult.ErrorCode
import tachiyomi.core.common.preference.Preference
import tachiyomi.i18n.MR
import java.util.Base64

/**
 * A provider of the OpenAI chat API: where it answers, the model it defaults to, whether it wants a key, and the
 * models the picker puts first (a fast one, then a stronger one), each shown only while the server still lists it.
 */
enum class AiPreset(
    val label: String,
    val baseUrl: String,
    val model: String,
    val needsKey: Boolean,
    val recommended: List<String> = listOfNotNull(model.ifBlank { null }),
) {
    OPENAI("OpenAI", "https://api.openai.com/v1", "gpt-5.4-mini", true, listOf("gpt-5.4-mini", "gpt-5.5")),
    DEEPSEEK("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat", true),
    NVIDIA_NIM("NVIDIA NIM", "https://integrate.api.nvidia.com/v1", "meta/llama-3.1-70b-instruct", true),
    OLLAMA("Ollama", "http://localhost:11434/v1", "llama3.1", false),
    OPENROUTER("OpenRouter", "https://openrouter.ai/api/v1", "openai/gpt-5.4-mini", true),

    // Google's -latest names follow its newest model, so this default does not go stale as versions retire
    GEMINI(
        "Gemini",
        "https://generativelanguage.googleapis.com/v1beta/openai",
        "gemini-flash-latest",
        true,
        listOf("gemini-flash-latest", "gemini-pro-latest"),
    ),

    // Its router takes a token; it offers too many models for one default, so one is picked from its list
    HUGGINGFACE("Hugging Face", "https://router.huggingface.co/v1", "", true),

    /** Any other server speaking the same API, such as LM Studio: its address and model are the user's. */
    CUSTOM("Other", "", "", false),
}

/**
 * An OpenAI-compatible server. [presetOf], [modelOf] and [thinkingOf] are the text engine's by default; the manga page
 * reader passes its own, so it can run another model on the same provider, whose address and key stay the preset's.
 */
class AiEngine(
    http: TranslationHttp,
    private val preferences: TranslationPreferences,
    private val presetOf: Preference<String> = preferences.aiPreset(),
    private val modelOf: (preset: String) -> Preference<String> = preferences::aiModel,
    private val thinkingOf: (preset: String) -> Preference<String> = preferences::aiThinking,
) : NetworkTranslationEngine(http),
    ReadsImages {

    override val id = ID

    // Another server has no name of its own, so the reader's line names the model it ran
    override val name get() = if (preset == AiPreset.CUSTOM) model else preset.label
    override val requiresApiKey get() = preset.needsKey

    // Other is any server: a key set there, or in its address, means a hosted one, which bills like Custom HTTP's
    override val credentials get() = endpoint().let {
        Credentials(
            key = it.apiKey,
            // As typed, since a preset's own address holds nothing to keep off the screen
            address = preferences.aiBaseUrl(preset.name).get(),
            declared = preset == AiPreset.CUSTOM && preferences.aiCharges(preset.name).get(),
        )
    }
    override val tags = TagHandling.AS_WRITTEN
    override val takesPrompt = true
    override val batchCount = 40
    override val batchChars = 6_000

    private val preset get() = AiPreset.entries.firstOrNull { it.name == presetOf.get() }
        ?: AiPreset.OPENAI
    val model get() = endpoint().model

    // The thinking asked for too, so a change of the Thinking setting plans and translates anew
    override val cacheKey get() = endpoint().let { endpoint ->
        "$id:${endpoint.baseUrl}:${endpoint.model}" + effort(endpoint)?.let { ":thinking-$it" }.orEmpty()
    }

    private fun effort(endpoint: Endpoint) = effortOf(endpoint.model, sendsLocalSampling, thinkingOf(preset.name).get())

    override fun isConfigured() = endpoint().let {
        isAddress(it.baseUrl) && it.model.isNotBlank() && (!preset.needsKey || it.apiKey.isNotBlank())
    }

    // Ollama, and Other, which is how LM Studio is reached
    override val ledByDefault get() = preset == AiPreset.OLLAMA || preset == AiPreset.CUSTOM

    // Other counts as the user's own server too, so a qwen model there gets the sampling fields a hosted API may
    // refuse; kept apart from [ledByDefault] so changing one never moves the other
    private val sendsLocalSampling get() = preset == AiPreset.OLLAMA || preset == AiPreset.CUSTOM

    /** A preset's address, key and model, read together so a key always goes to its own preset's address. */
    private class Endpoint(val baseUrl: String, val apiKey: String, val model: String) {
        fun request(path: String) = requestTo("$baseUrl/$path").apply {
            apiKey.takeIf { it.isNotBlank() }?.let { userHeader("Authorization", "Bearer $it") }
        }
    }

    private fun endpoint() = preset.let { preset ->
        Endpoint(
            preferences.aiBaseUrl(preset.name).get().ifBlank { preset.baseUrl }.trimEnd('/'),
            preferences.aiApiKey(preset.name).get(),
            modelOf(preset.name).get().ifBlank { preset.model },
        )
    }

    // An OpenAI-compatible server lists its models at /models, as LM Studio, OpenRouter and NVIDIA NIM do
    override suspend fun models(): List<ListedModel> =
        listedModels(http.list(this, endpoint().request("models").get().build()))

    override val boxes get() = boxStyleOf(model)

    @EngineTransport
    override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String =
        chat(IMAGE_MAX_TOKENS) {
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") {
                                put("url", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg))
                            }
                        }
                        addJsonObject {
                            put("type", "text")
                            put("text", prompt)
                        }
                    }
                }
            }
        }.let { if (cutShort(it)) throw AiContract.cutOff() else textOf(it) }

    // By the preset picked now, so switching provider shows that provider's own address, key and model
    override fun settings() = listOfNotNull(
        EngineSetting.Choice(
            presetOf,
            MR.strings.pref_translation_ai_provider,
            AiPreset.entries.associate { it.name to it.label },
        ),
        EngineSetting.Address(preferences.aiBaseUrl(preset.name), default = preset.baseUrl),
        EngineSetting.Key(preferences.aiApiKey(preset.name)).takeIf { preset.needsKey || preset == AiPreset.CUSTOM },
        EngineSetting.Charges(preferences.aiCharges(preset.name)) { Spending.findsCredential(this) }
            .takeIf { preset == AiPreset.CUSTOM },
        EngineSetting.Model(modelOf(preset.name), default = preset.model, preset.recommended),
        EngineSetting.Options(
            thinkingOf(preset.name),
            MR.strings.pref_translation_ai_thinking,
            mapOf(
                TranslationPreferences.THINKING_AUTO to MR.strings.translation_ai_thinking_auto,
                TranslationPreferences.THINKING_OFF to MR.strings.off,
                TranslationPreferences.THINKING_ON to MR.strings.on,
            ),
        ).takeIf { sendsLocalSampling },
    )

    @Serializable
    private class Message(val role: String, val content: String)

    override suspend fun send(texts: List<String>, request: TranslationRequest): Answer {
        val messages = buildList {
            add(Message("system", AiContract.instruction(request)))
            AiContract.contextOf(request.context)?.let { add(Message("user", it)) }
            add(Message("user", AiContract.contractInput(texts, request)))
        }
        val body = chat(TEXT_MAX_TOKENS) {
            put("messages", engineJson.encodeToJsonElement(messages))
        }
        return AiContract.answerOf(texts, cut = cutShort(body)) { textOf(body) }
    }

    // The server, model and effort refused, so later requests asking the same go without the field at once
    @Volatile
    private var refusedThinking: String? = null

    /**
     * A chat request of [messages] with the preset's fields, its answer's body. A server that refuses the thinking
     * field (vLLM before about 0.18 takes no reasoning effort of none) is asked once more without it, through the
     * chat template's own switch where thinking is to be off, and is not sent it again. An answer cut off at its cap is
     * not sent again here: asking again is the caller's one re-ask (a chunk's in [reikai.translate.PaidRequests], a
     * reader's second ask of a page), so a question never goes out a third time.
     */
    private suspend fun chat(maxTokens: Int, messages: JsonObjectBuilder.() -> Unit): String {
        val endpoint = endpoint()
        val effort = effort(endpoint)
        suspend fun ask(refused: Boolean): String {
            val body = buildJsonObject {
                put("model", endpoint.model)
                messages()
                fieldsOf(
                    preset,
                    endpoint.model,
                    sendsLocalSampling,
                    maxTokens,
                    effort,
                    refused,
                ).forEach { (key, value) ->
                    put(key, value)
                }
            }
            val call = endpoint.request("chat/completions")
                .post(body.toString().toRequestBody(JSON_BODY))
                .build()
            return http.call(this, call).also { AiContract.meter(it, "prompt_tokens", "completion_tokens") }
        }
        val server = "${endpoint.baseUrl} ${endpoint.model} $effort"
        if (effort == null || refusedThinking == server) return ask(refused = effort != null)
        return try {
            ask(refused = false)
        } catch (e: TranslationFailure) {
            if (!refusesThinking(e)) throw e
            refusedThinking = server
            ask(refused = true)
        }
    }

    companion object {
        const val ID = 2L

        // A page's regions run to about a thousand tokens; a text batch can be four times that with its names
        private const val IMAGE_MAX_TOKENS = 4_096
        private const val TEXT_MAX_TOKENS = 8_192

        // A thinking model's reasoning counts toward the cap: Gemma 4 26B wrote up to 20,000 characters of it on a page
        private const val THINKING_MAX_TOKENS = 16_384
        private const val THINKS = "high"
        private const val NO_THINKING = "none"

        /**
         * Qwen's own sampling advice: without it a Qwen model can repeat one line of its answer until the cap or the
         * timeout. top_k and repeat_penalty go only to a server on the user's machine, since a hosted API may refuse
         * a field the OpenAI API lacks. Other models keep their server's defaults.
         */
        fun samplingOf(model: String, local: Boolean, maxTokens: Int): Map<String, JsonPrimitive> =
            if (!isQwen(model)) {
                emptyMap()
            } else {
                buildMap {
                    put("temperature", JsonPrimitive(0.7))
                    put("top_p", JsonPrimitive(0.8))
                    put("presence_penalty", JsonPrimitive(1.5))
                    put("max_tokens", JsonPrimitive(maxTokens))
                    if (local) {
                        put("top_k", JsonPrimitive(20))
                        put("repeat_penalty", JsonPrimitive(1.1))
                    }
                }
            }

        /**
         * What a request sends beyond its messages: a Qwen model's sampling ([samplingOf], which caps it already), else
         * a cap on the answer's length where the preset's server documents both the field and a limit its models all
         * take, so a runaway answer costs a bounded amount. Elsewhere none: a server rejects a cap above the model's own
         * output limit, which on NVIDIA, Hugging Face, OpenRouter and Other varies by model, and fails every request.
         */
        fun fieldsOf(
            preset: AiPreset,
            model: String,
            local: Boolean,
            qwenMaxTokens: Int,
            effort: String? = null,
            refused: Boolean = false,
        ): Map<String, JsonElement> =
            samplingOf(model, local, if (effort == THINKS) THINKING_MAX_TOKENS else qwenMaxTokens).ifEmpty {
                when (preset) {
                    // Reasoning counts toward it, hence the room; every GPT-5 model takes far more
                    AiPreset.OPENAI -> mapOf("max_completion_tokens" to JsonPrimitive(16_000))
                    // deepseek-chat's documented output limit, which the API refuses to be asked past
                    AiPreset.DEEPSEEK -> mapOf("max_tokens" to JsonPrimitive(8_192))
                    // Measured: thinking counts toward it, and a cap past the model's limit is taken, not refused
                    AiPreset.GEMINI -> mapOf("max_tokens" to JsonPrimitive(16_000))
                    AiPreset.NVIDIA_NIM, AiPreset.OLLAMA, AiPreset.OPENROUTER, AiPreset.HUGGINGFACE, AiPreset.CUSTOM,
                    -> emptyMap()
                }
            } + thinkingFields(effort, refused)

        /**
         * The reasoning effort a server on the user's machine is asked for by the Thinking setting: none for Off, high
         * for On, and none for a Qwen under Automatic, since Qwen 3.6 and 4 read a page worse while thinking and can
         * spend the whole cap on it; null leaves the model its server's way. LM Studio, Ollama, llama.cpp, SGLang and
         * vLLM all take it, LM Studio over its own thinking switch.
         */
        fun effortOf(model: String, local: Boolean, thinking: String): String? = when {
            !local -> null
            thinking == TranslationPreferences.THINKING_ON -> THINKS
            thinking == TranslationPreferences.THINKING_OFF -> NO_THINKING
            thinking == TranslationPreferences.THINKING_AUTO && isQwen(model) -> NO_THINKING
            else -> null
        }

        // A server that refused the effort is asked not to think by the chat template's own switch, which old vLLM and
        // llama.cpp take; one that refused thinking is left its own way
        private fun thinkingFields(effort: String?, refused: Boolean): Map<String, JsonElement> = when {
            effort == null -> emptyMap()
            !refused -> mapOf("reasoning_effort" to JsonPrimitive(effort))
            effort == NO_THINKING -> mapOf("chat_template_kwargs" to buildJsonObject { put("enable_thinking", false) })
            else -> emptyMap()
        }

        /**
         * Whether [failure] is a server refusing the reasoning field: a 400 or 422 naming it, as LM Studio and vLLM do,
         * or its value, as Ollama does; never another failure whose message only holds the word (a model's name).
         */
        fun refusesThinking(failure: TranslationFailure): Boolean = failure.message.orEmpty().let { message ->
            (message.startsWith("HTTP 400") || message.startsWith("HTTP 422")) &&
                (message.contains("reasoning_effort") || message.contains("reasoning value", ignoreCase = true))
        }

        /** Whether a chat answer stopped at its length cap, as one repeating itself does. */
        private fun cutShort(body: String): Boolean = engineJson.parseToJsonElement(body).jsonObject["choices"]
            ?.jsonArray
            ?.firstOrNull()?.jsonObject?.get("finish_reason")?.jsonPrimitive?.content == "length"

        /**
         * A chat answer's content, given as a string or as text parts (Gemini sends either). A refusal (OpenAI's
         * `refusal`, a provider's content filter) is no unreadable answer: another model may take it, so it says so.
         */
        private fun textOf(body: String): String {
            val choice = engineJson.parseToJsonElement(body).jsonObject["choices"]?.jsonArray?.firstOrNull()?.jsonObject
            val message = choice?.get("message")?.jsonObject
            if (!message?.get("refusal")?.stringOrNull().isNullOrBlank() ||
                choice?.get("finish_reason")?.stringOrNull() == "content_filter"
            ) {
                throw TranslationFailure("The model declined to answer", ErrorCode.DECLINED)
            }
            val content = message?.get("content")
            requireNotNull(content) { "No message in the answer" }
            return when (content) {
                is JsonPrimitive -> content.content
                is JsonArray -> content.joinToString("") {
                    (it as? JsonObject)?.get("text")?.jsonPrimitive?.content.orEmpty()
                }
                else -> ""
            }
        }
    }
}
