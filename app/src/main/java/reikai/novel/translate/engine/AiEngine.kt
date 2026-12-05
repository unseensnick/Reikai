// Ported from Tsundoku (tsundoku d73638cd0, Apache-2.0): its OpenAI, DeepSeek, NVIDIA NIM and Ollama engines, near
// copies of one request, folded into one OpenAI-compatible engine with a preset per provider; its default prompt
// is TranslationPromptDefaults'. A batch is one request here, where Tsundoku sent one per text.
package reikai.novel.translate.engine

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import reikai.domain.translate.TranslationPreferences
import java.util.Locale

/** A provider of the OpenAI chat API: where it answers, the model it defaults to, and whether it wants a key. */
enum class AiPreset(val label: String, val baseUrl: String, val model: String, val needsKey: Boolean) {
    OPENAI("OpenAI", "https://api.openai.com/v1", "gpt-4o-mini", true),
    DEEPSEEK("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat", true),
    NVIDIA_NIM("NVIDIA NIM", "https://integrate.api.nvidia.com/v1", "meta/llama-3.1-70b-instruct", true),
    OLLAMA("Ollama", "http://localhost:11434/v1", "llama3.1", false),
    OPENROUTER("OpenRouter", "https://openrouter.ai/api/v1", "openai/gpt-4o-mini", true),
    GEMINI("Gemini", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.0-flash", true),

    /** Any other server speaking the same API, such as LM Studio: its address and model are the user's. */
    CUSTOM("Other", "", "", false),
}

class AiEngine(http: TranslationHttp, private val preferences: TranslationPreferences) : NetworkTranslationEngine(
    http,
) {

    override val id = ID

    // Another server has no name of its own, so the reader's line names the model it ran
    override val name get() = if (preset == AiPreset.CUSTOM) model else preset.label
    override val requiresApiKey get() = preset.needsKey
    override val tags = TagHandling.AS_WRITTEN
    override val maxBatchCount = 40
    override val maxBatchChars = 6_000

    private val preset get() = AiPreset.entries.firstOrNull { it.name == preferences.aiPreset().get() }
        ?: AiPreset.OPENAI
    private val baseUrl get() = preferences.aiBaseUrl().get().ifBlank { preset.baseUrl }.trimEnd('/')
    val model get() = preferences.aiModel().get().ifBlank { preset.model }
    override val cacheKey get() = "$id:$baseUrl:$model"

    override fun isConfigured() =
        baseUrl.isNotBlank() && model.isNotBlank() && (!preset.needsKey || preferences.aiApiKey().get().isNotBlank())

    @Serializable
    private class Message(val role: String, val content: String)

    @Serializable
    private class Body(val model: String, val messages: List<Message>)

    override suspend fun send(texts: List<String>, request: TranslationRequest): Answer {
        val messages = buildList {
            add(Message("system", instruction(request)))
            if (request.context.isNotEmpty()) add(Message("user", CONTEXT_LEAD + request.context.joinToString("\n")))
            add(Message("user", engineJson.encodeToString(texts)))
        }
        val call = Request.Builder()
            .url("$baseUrl/chat/completions")
            .post(engineJson.encodeToString(Body(model, messages)).toRequestBody("application/json".toMediaType()))
            .apply {
                preferences.aiApiKey().get().takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") }
            }
            .build()
        return answerOf(http.call(this, call), texts)
    }

    companion object {
        const val ID = 2L

        /** Translate, from Tsundoku's default prompt; `{SOURCE_LANG}` and `{TARGET_LANG}` are filled in. */
        const val DEFAULT_PROMPT = """You are a professional translator specializing in novel/fiction translation. Translate the following text from {SOURCE_LANG} to {TARGET_LANG}.
Rules:
- Maintain the author's writing style and tone
- Keep character names consistent
- Do not summarize, merge, or split the text
- Do not add explanations or notes"""

        /** Appended after the user's prompt, where no edit reaches it, so no prompt can break the answer's shape. */
        const val CONTRACT = """

The input is a JSON array of strings. Translate each one and reply with only a JSON object, with no other text and no code fence: {"translations": [...]}, holding exactly one translated string per input string, in the same order.
Text such as <b1>...</b1> or <i2>...</i2> marks formatting: keep every such tag, with the same name and number, around the words that carry it in your translation, each one closed and nested as in the input.
A string already in the target language is returned unchanged."""

        const val NAMES = """
Also add "names" to the object: the proper names the strings contain (characters, places, families or households, organisations, events), each as {"source": the spelling in the input, "target": your spelling, "kind": "character", "place", "family", "organisation" or "event"}."""

        const val CONTEXT_LEAD = "For context only, do not translate:\n"

        private val thinking = Regex("<think>[\\s\\S]*?</think>")

        fun instruction(request: TranslationRequest): String = buildString {
            append(
                (request.prompt ?: DEFAULT_PROMPT)
                    .replace("{SOURCE_LANG}", languageName(request.from))
                    .replace("{TARGET_LANG}", languageName(request.to))
                    .replace("{TEXT}", ""),
            )
            append(CONTRACT)
            if (request.terms.isNotEmpty()) {
                append("\nSpell these names as given:\n")
                request.terms.forEach { (source, target) -> append(source).append(" = ").append(target).append('\n') }
            }
            if (request.learnNames) append(NAMES)
        }

        fun languageName(code: String): String =
            if (code ==
                "auto"
            ) {
                "the language it is written in"
            } else {
                Locale.forLanguageTag(code).getDisplayName(Locale.ENGLISH)
            }

        /**
         * A chat answer read as the contract asks: content given as a string or as text parts (Gemini sends either),
         * a reasoning block and code fences dropped, and the object between the first `{` and the last `}`. A
         * malformed `names` costs the names, never the translations; a name is kept only if its source is in [sent].
         */
        private fun answerOf(body: String, sent: List<String>): Answer {
            val content = engineJson.parseToJsonElement(body).jsonObject["choices"]?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("message")?.jsonObject?.get("content")
            requireNotNull(content) { "No message in the answer" }
            val text = when (content) {
                is JsonPrimitive -> content.content
                is JsonArray -> content.joinToString("") {
                    (it as? JsonObject)?.get("text")?.jsonPrimitive?.content.orEmpty()
                }
                else -> ""
            }.replace(thinking, "")
            val start = text.indexOf('{')
            val end = text.lastIndexOf('}')
            require(start in 0..<end) { "No JSON object in the answer" }
            val answer = engineJson.parseToJsonElement(text.substring(start, end + 1)).jsonObject
            val translations = requireNotNull(answer["translations"]) { "No translations in the answer" }
                .jsonArray.map { it.jsonPrimitive.content }
            val joined = sent.joinToString("\n")
            val names = runCatching {
                answer["names"]?.jsonArray.orEmpty().map { it.jsonObject }.map { name ->
                    LearnedName(
                        name["source"]!!.jsonPrimitive.content.trim(),
                        name["target"]!!.jsonPrimitive.content.trim(),
                        name["kind"]?.jsonPrimitive?.content.orEmpty(),
                    )
                }
            }.getOrDefault(emptyList())
                .filter { it.source.length >= 2 && it.target.isNotEmpty() && it.source in joined }
            return Answer(translations, names = names)
        }
    }
}
