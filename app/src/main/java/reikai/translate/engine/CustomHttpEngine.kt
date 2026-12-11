package reikai.translate.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import reikai.domain.translate.TranslationPreferences
import tachiyomi.i18n.MR
import java.net.URLEncoder

/**
 * A translation service of the user's own, described rather than coded, as Tsundoku's `CustomHttpTranslateEngine`
 * has it: where it is, POST or GET, extra headers, the request with placeholders, and where in the answer the
 * translations are. Plain text only, since how an unknown service treats tags cannot be known; no prompt or glossary.
 */
class CustomHttpEngine(http: TranslationHttp, private val preferences: TranslationPreferences) :
    NetworkTranslationEngine(http) {

    override val id = ID
    override val name = "Custom HTTP"
    override val requiresApiKey = false
    override val tags = TagHandling.NONE

    // Its key is optional, so a credential is what says the service behind it bills: the key, or a header carrying one
    override val chargesPerUse get() = preferences.customHttpApiKey().get().isNotBlank() ||
        headersOf(preferences.customHttpHeaders().get()).any { (name, _) -> carriesCredential(name) }

    private val template get() = preferences.customHttpTemplate().get()

    // Only a request that carries every text can take a batch
    override val maxBatchCount get() = if (TEXTS in template) 20 else 1
    override val maxBatchChars = 6_000

    override val cacheKey get() =
        listOf(id, preferences.customHttpUrl().get(), template, preferences.customHttpPath().get()).joinToString(":")

    override fun isConfigured() = preferences.customHttpUrl().get().isNotBlank()

    override fun settings() = listOf(
        EngineSetting.Address(preferences.customHttpUrl()),
        EngineSetting.Key(preferences.customHttpApiKey()),
        EngineSetting.Choice(
            preferences.customHttpMethod(),
            MR.strings.pref_translation_method,
            mapOf("POST" to "POST", "GET" to "GET"),
        ),
        EngineSetting.Text(preferences.customHttpHeaders(), MR.strings.pref_translation_headers, hidden = true),
        EngineSetting.Text(preferences.customHttpTemplate(), MR.strings.pref_translation_request),
        EngineSetting.Text(preferences.customHttpPath(), MR.strings.pref_translation_answer_path),
    )

    override suspend fun send(texts: List<String>, request: TranslationRequest): Answer {
        val get = preferences.customHttpMethod().get().equals("GET", ignoreCase = true)
        val url = filled(preferences.customHttpUrl().get(), texts, request, encode = true)
        val call = Request.Builder().url(url).apply {
            if (!get) post(filled(template, texts, request, encode = false).toRequestBody(JSON))
            preferences.customHttpApiKey().get().takeIf { it.isNotBlank() }
                ?.let { header("Authorization", "Bearer $it") }
            headersOf(preferences.customHttpHeaders().get()).forEach { (name, value) -> header(name, value) }
        }.build()
        return Answer(translationsOf(http.call(this, call), preferences.customHttpPath().get(), texts.size))
    }

    companion object {
        const val ID = 10L

        private const val TEXTS = "{texts}"
        private val JSON = "application/json".toMediaType()

        /**
         * [template] with its placeholders filled: `{texts}` as a JSON array of every text, `{text}` as the first one
         * as a JSON string, `{source}` and `{target}`; each is URL-encoded instead where [encode], for an address.
         */
        internal fun filled(
            template: String,
            texts: List<String>,
            request: TranslationRequest,
            encode: Boolean,
        ): String {
            fun value(raw: String, json: String) = if (encode) URLEncoder.encode(raw, "UTF-8") else json
            val first = texts.firstOrNull().orEmpty()
            return template
                .replace(TEXTS, value(texts.joinToString("\n"), engineJson.encodeToString(texts)))
                .replace("{text}", value(first, engineJson.encodeToString(first)))
                .replace("{source}", value(request.from, request.from))
                .replace("{target}", value(request.to, request.to))
        }

        /** Whether a header named [name] carries a credential (Authorization, x-api-key, a token), not a format. */
        internal fun carriesCredential(name: String): Boolean =
            name.lowercase().let { lower -> CREDENTIAL_PARTS.any { it in lower } }

        private val CREDENTIAL_PARTS = listOf("auth", "key", "token")

        /** `Name: value` lines; one with no colon or no name is skipped. */
        internal fun headersOf(lines: String): List<Pair<String, String>> = lines.lines().mapNotNull { line ->
            val at = line.indexOf(':')
            if (at <= 0) return@mapNotNull null
            line.take(at).trim().takeIf { it.isNotEmpty() }?.let { it to line.substring(at + 1).trim() }
        }

        /**
         * The texts at [path] in [body]: an array of strings, or of objects holding one as `text`, `translatedText`
         * or `translation`; a single string answers a single text.
         */
        internal fun translationsOf(body: String, path: String, count: Int): List<String> {
            var at: JsonElement = engineJson.parseToJsonElement(body)
            path.split('.').filter { it.isNotBlank() }.forEach { segment ->
                val match = requireNotNull(SEGMENT.matchEntire(segment.trim())) { "Unreadable answer path: $path" }
                val (name, index) = match.destructured
                if (name.isNotEmpty()) at = requireNotNull((at as? JsonObject)?.get(name)) { "No $name in the answer" }
                if (index.isNotEmpty()) {
                    at = requireNotNull((at as? JsonArray)?.getOrNull(index.toInt())) { "No item $index in the answer" }
                }
            }
            return when (val found = at) {
                is JsonArray -> found.map { item ->
                    (item as? JsonObject)?.let { fields -> FIELDS.firstNotNullOfOrNull { fields[it]?.stringOrNull() } }
                        ?: item.answerText()
                }
                is JsonPrimitive -> listOf(found.answerText()).also { require(count == 1) { "One text for $count" } }
                else -> throw IllegalArgumentException("No translations at $path")
            }
        }

        private val SEGMENT = Regex("""([^\[\]]*)(?:\[(\d+)])?""")
        private val FIELDS = listOf("text", "translatedText", "translation")
    }
}
