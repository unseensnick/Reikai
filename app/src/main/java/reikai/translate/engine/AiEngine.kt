// Ported from Tsundoku (tsundoku d73638cd0, Apache-2.0): its OpenAI, DeepSeek, NVIDIA NIM and Ollama engines, near
// copies of one request, folded into one OpenAI-compatible engine with a preset per provider; its default prompt
// is TranslationPromptDefaults'. A batch is one request here, where Tsundoku sent one per text.
package reikai.translate.engine

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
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
import reikai.domain.translate.CHARACTER_KIND
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.translate.ChapterTranslationService
import reikai.translate.ChapterTranslationService.Companion.sameLanguage
import reikai.translate.engine.TranslationResult.Broken
import reikai.translate.engine.TranslationResult.ErrorCode
import tachiyomi.core.common.preference.Preference
import tachiyomi.i18n.MR
import java.util.Base64
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln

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
        }.let { if (cutShort(it)) throw cutOff() else textOf(it) }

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
            add(Message("system", instruction(request)))
            contextOf(request.context)?.let { add(Message("user", it)) }
            add(Message("user", contractInput(texts, request)))
        }
        val body = chat(TEXT_MAX_TOKENS) {
            put("messages", engineJson.encodeToJsonElement(messages))
        }
        return answerOf(texts, cut = cutShort(body)) { textOf(body) }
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
            return http.call(this, call).also { meter(it, "prompt_tokens", "completion_tokens") }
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

    /** The one list an object holds under [key], which an answer may give bare: it counts if every item [holds]. */
    class BareList(val key: String, val holds: (JsonElement) -> Boolean)

    companion object {
        const val ID = 2L

        // Worded as it always was, so the translate contract is unchanged; a rewrite answers under the same JSON field
        private const val TAGS = "Text such as <b1>...</b1> or <i2>...</i2> marks formatting: keep every such tag, " +
            "with the same name and number, around the words that carry it in your translation, each one closed " +
            "and nested as in the input."

        /** Appended after the user's prompt, where no edit reaches it, so no prompt can break the answer's shape. */
        const val CONTRACT = """

The input is a JSON object of strings, each under its own id. Translate each one and reply with only a JSON object, with no other text and no code fence: {"translations": {"1": "...", ...}}, holding every id of the input with the translation of its own string. Never join two strings under one id, even where they read as one sentence.
$TAGS
A string already in the target language is returned unchanged."""

        /**
         * [CONTRACT] for a rewrite (Improve), whose input is already in the target language: "returned unchanged"
         * would contradict a prompt asking to smooth every line, so what changes is the prompt's to say.
         */
        const val REWRITE_CONTRACT = """

The input is a JSON object of strings, each under its own id. Rewrite each one as asked above and reply with only a JSON object, with no other text and no code fence: {"translations": {"1": "...", ...}}, holding every id of the input with the rewrite of its own string. Never join two strings under one id, even where they read as one sentence.
$TAGS"""

        /** How [spellings] starts, so a question can be told apart from the names it lists. */
        const val SPELLINGS = "\nSpell these names as given:\n"

        // The character kind is the one the glossary offers to a series' character sheet (CHARACTER_KIND)
        const val NAMES = """
Also add "names" to the object: the proper names the strings contain (characters, places, families or households, organisations, events), each as {"source": the spelling in the input, "target": your spelling, "kind": "$CHARACTER_KIND", "place", "family", "organisation" or "event"}."""

        const val CONTEXT_LEAD = "For context only, do not translate:\n"
        const val CONTEXT_TRANSLATED = "\nAs translated so far:\n"

        /** The text before a batch, then its translation where every unit of it has one, so the two read as a pair. */
        fun contextOf(context: List<ContextUnit>): String? {
            if (context.isEmpty()) return null
            val translations = context.map { it.translation }.takeIf { all -> all.none { it == null } }
            return CONTEXT_LEAD + context.joinToString("\n") { it.text } +
                translations?.let { CONTEXT_TRANSLATED + it.joinToString("\n") }.orEmpty()
        }

        /**
         * The JSON object a model answered with: a reasoning block and anything around the outermost braces dropped.
         * An answer in several objects one after another, as some models give the names after the translations, is
         * read as one, the first of each key kept. Where the object asked for holds one list, an answer that is that
         * bare list (as Qwen4 gives a page's regions) is read as the object, if [list] says its items are the list's.
         */
        fun answerObject(answerText: String, list: BareList? = null): JsonObject {
            val text = answerText.replace(thinking, "")
            list?.let { bareList(text, it) }?.let { return it }
            val start = text.indexOf('{')
            val end = text.lastIndexOf('}')
            require(start in 0..<end) { "No JSON object in the answer" }
            val whole = text.substring(start, end + 1)
            return runCatching { engineJson.parseToJsonElement(whole).jsonObject }.getOrElse { error ->
                (parsed(whole) as? JsonObject)?.let { return it }
                val parts = objectsIn(whole).map { parsed(it) as? JsonObject }
                if (parts.size < 2 || null in parts) throw error
                val merged = LinkedHashMap<String, JsonElement>()
                parts.filterNotNull().forEach { part ->
                    part.forEach { (key, value) -> merged.putIfAbsent(key, value) }
                }
                JsonObject(merged)
            }
        }

        /** As [answerObject], null where the answer holds no object to read. */
        fun answerObjectOrNull(answerText: String, list: BareList? = null): JsonObject? = try {
            answerObject(answerText, list)
        } catch (_: IllegalArgumentException) {
            null
        }

        // Any item: one that is not text is read as that unit left unanswered (contractAnswer)
        private val translationList = BareList("translations") { true }

        // An answer whose first bracket opens a list that parses whole, of the items asked for; a list of anything else
        // (a page's lines as bare strings) is left to the object reading, which refuses it, so it is asked again
        private fun bareList(text: String, list: BareList): JsonObject? {
            val start = text.indexOf('[')
            val brace = text.indexOf('{')
            val end = text.lastIndexOf(']')
            if (start !in 0..<end || brace in 0..<start) return null
            val array =
                (parsed(text.substring(start, end + 1)) as? JsonArray)?.takeIf { it.all(list.holds) } ?: return null
            return JsonObject(mapOf(list.key to array))
        }

        // Strictly, then leniently, as a model writing JavaScript rather than JSON leaves its keys unquoted; null when
        // neither reads it
        private fun parsed(text: String): JsonElement? = runCatching { engineJson.parseToJsonElement(text) }
            .recoverCatching { lenientJson.parseToJsonElement(text) }.getOrNull()

        private val lenientJson = Json(engineJson) { isLenient = true }

        // The top-level {...} spans of text, in order, braces inside strings ignored
        private fun objectsIn(text: String): List<String> {
            val spans = mutableListOf<String>()
            var depth = 0
            var from = 0
            var inString = false
            var escaped = false
            text.forEachIndexed { i, c ->
                when {
                    escaped -> escaped = false
                    inString && c == '\\' -> escaped = true
                    c == '"' -> inString = !inString
                    inString -> Unit
                    c == '{' -> if (depth++ == 0) from = i
                    c == '}' && depth > 0 -> if (--depth == 0) spans += text.substring(from, i + 1)
                }
            }
            return spans
        }

        private val thinking = Regex("<think>[\\s\\S]*?</think>")

        /** A prompt's placeholders filled for a text from [from] into [to]; the text itself goes apart, so none. */
        fun filled(prompt: String, from: String, to: String): String = prompt
            .replace("{SOURCE_LANG}", languageName(from))
            .replace("{TARGET_LANG}", languageName(to))
            .replace("{TEXT}", "")

        fun instruction(request: TranslationRequest): String = buildString {
            append(filled(request.prompt ?: TranslationPrompt.TRANSLATE_TEXT, request.from, request.to))
            append(if (sameLanguage(request.from, request.to)) REWRITE_CONTRACT else CONTRACT)
            append(spellings(request.terms))
            if (request.learnNames) append(NAMES)
        }

        /** [terms] as a prompt lists them, each source with the spelling to give it; empty for none. */
        fun spellings(terms: List<Pair<String, String>>): String = buildString {
            if (terms.isEmpty()) return@buildString
            append(SPELLINGS)
            terms.forEach { (source, target) -> append(source).append(" = ").append(target).append('\n') }
        }

        /**
         * The names [answer] lists as [NAMES] asks, each kept only if its source is in [sent], the glossary could hold
         * it ([GlossaryTerm.isStorable]), and it is given a spelling other than itself, as a user's own is; a malformed
         * list costs the names and nothing else.
         */
        fun learnedNames(answer: JsonObject, sent: String): List<LearnedName> = runCatching {
            answer["names"]?.jsonArray.orEmpty().mapNotNull { name ->
                val fields = name as? JsonObject ?: return@mapNotNull null
                LearnedName(
                    fields["source"]?.stringOrNull()?.trim() ?: return@mapNotNull null,
                    fields["target"]?.stringOrNull()?.trim() ?: return@mapNotNull null,
                    fields["kind"]?.stringOrNull().orEmpty(),
                )
            }
        }.getOrDefault(emptyList())
            .filter {
                GlossaryTerm(it.source, it.target, it.kind, learned = true).isStorable &&
                    !it.target.equals(it.source, ignoreCase = true) && it.source in sent
            }

        fun languageName(code: String): String =
            if (code == ChapterTranslationService.AUTO) {
                "the language it is written in"
            } else {
                Locale.forLanguageTag(code).getDisplayName(Locale.ENGLISH)
            }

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

        private fun cutOff() = TranslationFailure(Broken.CUT_OFF.message, ErrorCode.BAD_ANSWER)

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

        /**
         * [texts] as [CONTRACT] sends them, each under its id, so the answer names which one each translation is. Led by
         * what [request] asks, since a model given bare strings after a context it is not to translate can hand dialogue
         * back as it was. In no key, as no wording around the texts is, or what is paid for would be asked again.
         */
        fun contractInput(texts: List<String>, request: TranslationRequest): String {
            val (from, to) = languageName(request.from) to languageName(request.to)
            val lead = if (sameLanguage(request.from, request.to)) {
                "Rewrite each string in $to as asked above:"
            } else {
                "Translate each string from $from to $to:"
            }
            return lead + "\n" + engineJson.encodeToString(texts.withIndex().associate { (i, text) -> idOf(i) to text })
        }

        private fun idOf(index: Int) = (index + 1).toString()

        /** [contractAnswer] of [text], as cut off where a [cut] one gives nothing to keep. */
        fun answerOf(sent: List<String>, cut: Boolean, text: () -> String): Answer = try {
            contractAnswer(text(), sent, cut)
        } catch (e: IllegalArgumentException) {
            throw if (cut) cutOff() else e
        }

        /**
         * An answer's text read as [CONTRACT] asks, for every engine that sends it: a reasoning block and code fences
         * dropped, the object between the first `{` and the last `}` or what is [salvaged] of a broken or [cut] one, and
         * the names [learnedNames] keeps against [sent]. Each of [sent] is read by its id, null where the model left it
         * out, and a merge ([withoutMerges]) null from where it starts. An id never sent, or given twice, makes the answer
         * unreadable, since every id after it may be one off. A list is read by position only where it holds one per text.
         */
        fun contractAnswer(answerText: String, sent: List<String>, cut: Boolean = false): Answer {
            var broken: Broken? = null
            val answer = try {
                // A whole draft would read as the answer the cut kept from coming
                require(!cut) { Broken.CUT_OFF.message }
                answerObject(answerText, translationList)
            } catch (e: IllegalArgumentException) {
                broken = if (cut) Broken.CUT_OFF else Broken.MISQUOTED
                salvaged(answerText.replace(thinking, "")) ?: throw e
            }
            // A model may give the ids bare, without the object around them
            val translations = answer["translations"]
                ?: answer.takeIf { it.keys.any { key -> key.toIntOrNull() != null } }
            val texts = when (translations) {
                is JsonObject -> {
                    val ids = sent.indices.map(::idOf)
                    val given = translations.keys.filter { it.toIntOrNull() != null }
                    require(given.all { it in ids }) { "The answer names a text that was not sent" }
                    // The parser keeps the last of a repeated key, so a repeat is read from the text it parsed, a draft
                    // in the model's thinking left out
                    val named = idKey.findAll(answerText.replace(thinking, "")).map { it.groupValues[1] }.toList()
                    require(named.size == named.toSet().size) { "The answer gives one id twice" }
                    val read = ids.map { translations[it]?.stringOrNull() }
                    // An id only inside another's line, in quotes the model took for the string's own: both lost
                    val swallowed = read.map { text ->
                        text?.let(idLike::findAll).orEmpty().map { it.groupValues[NUMBER] }
                            .filter { it in ids && it !in translations }.toList()
                    }
                    val said = translations.keys + swallowed.flatten()
                    val lost = sent.indices.filter { i ->
                        swallowed[i].isNotEmpty() || (broken != null && read[i] == null && idOf(i) in said)
                    }
                    withoutMerges(
                        read.mapIndexed { i, text -> text.takeUnless { i in lost } },
                        sent,
                        unsaid = sent.indices.filter { idOf(it) !in said },
                        lost = lost,
                    )
                }
                is JsonArray -> translations.takeIf { it.size == sent.size }?.map { it.stringOrNull() }
                else -> null
            }
            requireNotNull(texts) { "No translations in the answer" }
            return Answer(texts, names = learnedNames(answer, sent.joinToString("\n")), broken)
        }

        /**
         * What an answer that is no JSON (a curly quote closing a line, a cut at the length cap) still gives whole, by id,
         * so one broken line costs none of the others paid for; the broken ones null, so their ids are checked too. Null
         * where no line is whole, or the text does not open with the object: a draft, or thinking never closed, may be
         * what it holds. An id where none belongs is inside a line's words, so it and every one after it is not trusted.
         */
        private fun salvaged(answerText: String): JsonObject? {
            val text = answerText.replace(fence, "").trim()
            val first = opening.matchAt(text, 0)?.let { it.range.last + 1 } ?: return null
            val given = idLike.findAll(text).toList()
            if (given.firstOrNull()?.range?.first != first) return null
            val ids = given.map { it.groupValues[NUMBER] }
            require(ids.size == ids.toSet().size) { "The answer gives one id twice" }
            val placed = 1 + given.drop(1).takeWhile { it.groupValues[AFTER_A_LINE].isNotEmpty() }.size
            val lines = given.withIndex().associate { (i, id) ->
                val straight = id.groupValues[OPENED] == "\"" && id.groupValues[CLOSED] == "\""
                id.groupValues[NUMBER] to
                    (wholeString(text, id.range.last + 1).takeIf { straight && i < placed } ?: JsonNull)
            }
            return JsonObject(lines).takeIf { lines.values.any { it != JsonNull } }
        }

        // The JSON string starting at [start], null where it is none, holds an id, or goes on past its quote: half a line
        // with a quote inside would pass for all of it, so the next id or the object's end must follow
        private fun wholeString(text: String, start: Int): JsonElement? {
            var end = start + 1
            while (end < text.length && text[end] != '"') end += if (text[end] == '\\') 2 else 1
            if (text.getOrNull(start) != '"' || end >= text.length || !lineEnd.matchesAt(text, end + 1)) return null
            return text.substring(start, end + 1).takeUnless { idLike.containsMatchIn(it) }?.let(::parsed)
        }

        // The code fence around an answer
        private val fence = Regex("""^\s*```\w*|```\s*$""")

        // How the object opens, up to its first id. Android refuses a bare brace in a regex
        private val opening = Regex("""\{\s*(?:"translations"\s*:\s*\{\s*)?""")

        // An id as the object gives one, its quotes curly or not, and the end of the line before it where one ends there;
        // inside a string that is whole, straight quotes would be escaped
        private val idLike = Regex("""((?:["“”]|null)\s*,\s*)?(?<!\\)(["“”])(\d+)(["“”])\s*:\s*""")
        private const val AFTER_A_LINE = 1
        private const val OPENED = 2
        private const val NUMBER = 3
        private const val CLOSED = 4

        // The next id, its quotes curly or not, the names, or the object's end
        private val lineEnd = Regex("""\s*(?:,\s*["“”](?:\d+|names)["“”]\s*:|,?\s*\}\s*(?:[,\}]|$))""")

        // A JSON key of digits, not inside a string (where its quotes would be escaped)
        private val idKey = Regex("""(?<!\\)"(\d+)"\s*:""")

        /**
         * [texts] with a merge left unanswered: an answer whose length, at the batch's usual ratio, fits its own unit and
         * the next together better than its own, the next long enough to tell. In place, a missed merge costs one unit
         * read twice and a wrong call a paid answer, so it must be clear; numbered on (the last ids [unsaid], the
         * answers after it fitting the unit one further on), a missed merge keeps every later answer one unit off, so
         * fitting better by [CLEARLY] is enough, and a line [lost] there (given, but not to be read) may be the merge
         * itself, so nothing after it is kept. Why: translation.md, "Engines".
         */
        private fun withoutMerges(
            texts: List<String?>,
            sent: List<String>,
            unsaid: List<Int>,
            lost: List<Int>,
        ): List<String?> {
            val missing = texts.indices.filter { texts[it] == null }
            if (missing.isEmpty()) return texts
            val last = texts.indices.indexOfLast { it !in unsaid }
            fun mergedFrom(i: Int, through: Int, clear: Boolean): Boolean {
                val answer = texts[i] ?: return false
                // A short next unit (うん, ……) changes too little to tell a merge from a long answer
                if (i + 1 > texts.indices.last || sent[i + 1].length < maxOf(TELLS, sent[i].length / 2)) return false
                val ratios = texts.indices.filter { it != i && texts[it] != null && sent[it].isNotEmpty() }
                    .map { texts[it]!!.length.toDouble() / sent[it].length }.sorted()
                if (ratios.size < 2) return false
                val ratio = (ratios[(ratios.size - 1) / 2] + ratios[ratios.size / 2]) / 2
                fun off(text: String, length: Int) = abs(ln(maxOf(text.length, 1) / (ratio * maxOf(length, 1))))
                var own = off(answer, sent[i].length)
                var merged = off(answer, sent[i].length + sent[i + 1].length)
                (i + 1..through).forEach { j ->
                    texts[j]?.let {
                        own += off(it, sent[j].length)
                        merged += off(it, sent[j + 1].length)
                    }
                }
                return own - merged > CLEARLY && (!clear || 2 * merged < own)
            }
            val shifted = if (last == texts.lastIndex) {
                null
            } else {
                (0..last).firstOrNull { it in lost || mergedFrom(it, last, clear = false) }
            }
            return texts.mapIndexed { i, text ->
                text.takeUnless {
                    (shifted != null && i >= shifted) || (i + 1 in missing && mergedFrom(i, i, clear = true))
                }
            }
        }

        // The fewest characters a next unit needs before a merge with it can be told by length
        private const val TELLS = 4

        // How much worse, as the log of a length ratio (about 1.65 times), an answer must fit its own unit to be a merge;
        // in place it must also fit two units twice as closely
        private const val CLEARLY = 0.5

        /** Counts an answered request and the tokens its `usage` reports under the API's [prompt] and [answer]. */
        internal suspend fun meter(body: String, prompt: String, answer: String) {
            val usage = runCatching { engineJson.parseToJsonElement(body).jsonObject["usage"] as? JsonObject }
                .getOrNull()
            metered(
                (usage?.get(prompt) as? JsonPrimitive)?.content?.toLongOrNull(),
                (usage?.get(answer) as? JsonPrimitive)?.content?.toLongOrNull(),
            )
        }
    }
}
