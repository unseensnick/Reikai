package reikai.novel.translate.engine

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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import reikai.domain.translate.TranslationPreferences
import reikai.novel.translate.engine.TranslationResult.ErrorCode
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
    override val tags = TagHandling.AS_WRITTEN
    override val takesPrompt = true
    override val maxBatchCount = 40
    override val maxBatchChars = 6_000

    private val model get() = modelOf.get().ifBlank { DEFAULT_MODEL }
    override val cacheKey get() = "$id:$model"

    override fun isConfigured() = preferences.claudeApiKey().get().isNotBlank()

    override fun settings() = listOf(
        EngineSetting.Key(preferences.claudeApiKey()),
        EngineSetting.Model(modelOf, default = DEFAULT_MODEL, RECOMMENDED),
    )

    override val listsModels = true

    override suspend fun models(): List<ListedModel> {
        val call = Request.Builder().url("$MODELS_URL?limit=$MODELS_LIMIT").get()
            .header("x-api-key", preferences.claudeApiKey().get())
            .header("anthropic-version", API_VERSION)
            .build()
        return listedModels(http.call(this, call))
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
        // A refused request is answered by the model Anthropic routes it to, rather than failing the chapter
        val fallbacks: String = "default",
    )

    override suspend fun send(texts: List<String>, request: TranslationRequest): Answer {
        // One user turn, the context first, so the context is read as text before the units rather than as a turn
        val content = listOfNotNull(
            AiEngine.contextOf(request.context)?.let { Block(text = it) },
            Block(text = engineJson.encodeToString(texts)),
        )
        val body = Body(
            model = model,
            maxTokens = MAX_TOKENS,
            system = AiEngine.instruction(request),
            messages = listOf(Message("user", content)),
            outputConfig = Effort(EFFORT),
        )
        return AiEngine.contractAnswer(textOf(http.call(this, post(engineJson.encodeToString(body)))), texts)
    }

    override val boxes = BoxStyle.PIXELS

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
            put("fallbacks", "default")
        }
        return textOf(http.call(this, post(body.toString())))
    }

    private fun post(json: String) = Request.Builder()
        .url(URL)
        .header("x-api-key", preferences.claudeApiKey().get())
        .header("anthropic-version", API_VERSION)
        .header("anthropic-beta", FALLBACK_BETA)
        .post(json.toRequestBody("application/json".toMediaType()))
        .build()

    companion object {
        const val ID = 8L
        const val DEFAULT_MODEL = "claude-opus-5-5"
        private val RECOMMENDED = listOf("claude-haiku-5-5", "claude-sonnet-5-5", DEFAULT_MODEL)

        private const val URL = "https://api.anthropic.com/v1/messages"
        private const val MODELS_URL = "https://api.anthropic.com/v1/models"
        private const val MODELS_LIMIT = 100
        private const val API_VERSION = "2026-10-21"
        private const val FALLBACK_BETA = "server-side-fallback-2026-07-01"

        // Room for a batch's translations and the model's thinking; a cut-off answer is retried a unit at a time
        private const val MAX_TOKENS = 16_000

        // Translating a batch needs little reasoning, so it is asked for no more than the model's default
        private const val EFFORT = "medium"

        /** The text blocks of a Messages answer; a refusal fails the chapter rather than retrying. */
        private fun textOf(body: String): String {
            val answer = engineJson.parseToJsonElement(body).jsonObject
            if (answer["stop_reason"]?.jsonPrimitive?.content == "refusal") {
                throw TranslationFailure("Claude declined to answer", ErrorCode.BAD_ANSWER)
            }
            return answer["content"]?.jsonArray.orEmpty()
                .filter { it.jsonObject["type"]?.jsonPrimitive?.content == "text" }
                .joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.content.orEmpty() }
        }
    }
}
