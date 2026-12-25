package reikai.translate.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import reikai.domain.translate.TranslationPreferences
import reikai.translate.engine.TranslationResult.ErrorCode
import tachiyomi.core.common.preference.Preference
import java.util.Base64

/**
 * Anthropic's Messages API, which no OpenAI-compatible preset reaches: the same prompt, contract, glossary and
 * names as [AiEngine], sent as Claude takes them. Raw HTTP on [TranslationHttp] rather than Anthropic's SDK, so its
 * requests are paced, retried and mapped with every other engine's.
 */
class ClaudeEngine(
    http: TranslationHttp,
    private val preferences: TranslationPreferences,
    // The manga page reader passes its own, to read pages with another model than the one translating text
    private val modelOf: Preference<String> = preferences.claudeModel(),
) : NetworkTranslationEngine(http),
    ReadsImages {

    override val id = ID
    override val name = "Claude"
    override val requiresApiKey = true
    override val credentials get() = Credentials(key = preferences.claudeApiKey().get())
    override val tags = TagHandling.AS_WRITTEN
    override val takesPrompt = true
    override val batchCount = 40
    override val batchChars = 6_000

    private val model get() = modelOf.get().ifBlank { DEFAULT_MODEL }
    override val cacheKey get() = "$id:$model"

    override fun isConfigured() = preferences.claudeApiKey().get().isNotBlank()

    override fun settings() = listOf(
        EngineSetting.Key(preferences.claudeApiKey()),
        EngineSetting.Model(modelOf, default = DEFAULT_MODEL, RECOMMENDED),
    )

    override suspend fun models(): List<ListedModel> {
        val call = Request.Builder().url("$MODELS_URL?limit=$MODELS_LIMIT").get()
            .userHeader("x-api-key", preferences.claudeApiKey().get())
            .header("anthropic-version", API_VERSION)
            .build()
        return listedModels(http.list(this, call))
    }

    @Serializable
    private class Block(val type: String = "text", val text: String)

    @Serializable
    private class Message(val role: String, val content: List<Block>)

    @Serializable
    private class Effort(val effort: String)

    @Serializable
    private class Body(
        val model: String,
        @SerialName("max_tokens") val maxTokens: Int,
        val system: String,
        val messages: List<Message>,
        @SerialName("output_config") val outputConfig: Effort,
    )

    override suspend fun send(texts: List<String>, request: TranslationRequest): Answer {
        // One user turn, the context first, so the context is read as text before the units rather than as a turn
        val content = listOfNotNull(
            AiContract.contextOf(request.context)?.let { Block(text = it) },
            Block(text = AiContract.contractInput(texts, request)),
        )
        val body = Body(
            model = model,
            maxTokens = MAX_TOKENS,
            system = AiContract.instruction(request),
            messages = listOf(Message("user", content)),
            outputConfig = Effort(EFFORT),
        )
        val answer = call(engineJson.encodeToString(body))
        return AiContract.answerOf(texts, request, cut = cutShort(answer)) { textOf(answer) }
    }

    override val boxes = BoxStyle.PIXELS

    @EngineTransport
    override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String {
        val body = buildJsonObject {
            put("model", model)
            put("max_tokens", MAX_TOKENS)
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "image")
                            putJsonObject("source") {
                                put("type", "base64")
                                put("media_type", "image/jpeg")
                                put("data", Base64.getEncoder().encodeToString(jpeg))
                            }
                        }
                        addJsonObject {
                            put("type", "text")
                            put("text", prompt)
                        }
                    }
                }
            }
            putJsonObject("output_config") { put("effort", EFFORT) }
        }
        return call(body.toString()).let { if (cutShort(it)) throw AiContract.cutOff() else textOf(it) }
    }

    private suspend fun call(json: String) =
        http.call(this, post(json)).also { AiContract.meter(it, "input_tokens", "output_tokens") }

    private fun post(json: String) = Request.Builder()
        .url(URL)
        .userHeader("x-api-key", preferences.claudeApiKey().get())
        .header("anthropic-version", API_VERSION)
        .post(json.toRequestBody(JSON_BODY))
        .build()

    companion object {
        const val ID = 8L
        const val DEFAULT_MODEL = "claude-sonnet-5-5"
        private val RECOMMENDED = listOf("claude-haiku-5-5", DEFAULT_MODEL, "claude-opus-5-5")

        private const val URL = "https://api.anthropic.com/v1/messages"
        private const val MODELS_URL = "https://api.anthropic.com/v1/models"
        private const val MODELS_LIMIT = 100
        private const val API_VERSION = "2026-10-21"

        // Room for a batch's translations and the model's thinking; one cut off at it ends the call, since Claude charges
        private const val MAX_TOKENS = 16_000

        // Translating a batch needs little reasoning, so it is asked for no more than the model's default
        private const val EFFORT = "medium"

        // Whether an answer stopped at its length cap, or where the model had no more room for one
        private fun cutShort(body: String): Boolean =
            engineJson.parseToJsonElement(body).jsonObject["stop_reason"]?.jsonPrimitive?.content in
                setOf("max_tokens", "model_context_window_exceeded")

        /**
         * The text blocks of a Messages answer; a refusal fails the batch rather than retrying. No server-side
         * fallback is asked for: another model's answer would be kept under this model's key, so the backup engine
         * fills what a refusal leaves, under its own key and name.
         */
        private fun textOf(body: String): String {
            val answer = engineJson.parseToJsonElement(body).jsonObject
            if (answer["stop_reason"]?.jsonPrimitive?.content == "refusal") {
                throw TranslationFailure("Claude declined to answer", ErrorCode.DECLINED)
            }
            return answer["content"]?.jsonArray.orEmpty()
                .filter { it.jsonObject["type"]?.jsonPrimitive?.content == "text" }
                .joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.content.orEmpty() }
        }
    }
}
