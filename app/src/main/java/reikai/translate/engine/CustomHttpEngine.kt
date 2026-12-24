package reikai.translate.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

    override val credentials get() = Credentials(
        key = preferences.customHttpApiKey().get(),
        headers = headersOf(preferences.customHttpHeaders().get()).map { (name, _) -> name },
        headerValues = headersOf(preferences.customHttpHeaders().get()).map { (_, value) -> value },
        declared = preferences.customHttpCharges().get(),
        address = preferences.customHttpUrl().get(),
        body = template,
    )

    private val template get() = preferences.customHttpTemplate().get()

    private val isGet get() = preferences.customHttpMethod().get().equals("GET", ignoreCase = true)

    // What a request is filled from: over GET its address, else its body
    private val filledFrom get() = if (isGet) preferences.customHttpUrl().get() else template

    // Only a request that carries every text can take a batch
    override val batchCount get() = if (TEXTS in filledFrom) 20 else 1
    override val batchChars = 6_000

    override val cacheKey get() =
        listOf(id, preferences.customHttpUrl().get(), template, preferences.customHttpPath().get()).joinToString(":")

    override fun isConfigured() = isAddress(preferences.customHttpUrl().get())

    override fun settings() = listOf(
        // A service of the user's own may take its key anywhere in either, under any name
        EngineSetting.Address(preferences.customHttpUrl(), masked = true),
        EngineSetting.Key(preferences.customHttpApiKey()),
        EngineSetting.Charges(preferences.customHttpCharges()) { Spending.findsCredential(this) },
        EngineSetting.Choice(
            preferences.customHttpMethod(),
            MR.strings.pref_translation_method,
            mapOf("POST" to "POST", "GET" to "GET"),
        ),
        EngineSetting.Text(preferences.customHttpHeaders(), MR.strings.pref_translation_headers, hidden = true),
        EngineSetting.Text(preferences.customHttpTemplate(), MR.strings.pref_translation_request, hidden = true),
        EngineSetting.Text(preferences.customHttpPath(), MR.strings.pref_translation_answer_path),
    )

    override suspend fun send(texts: List<String>, request: TranslationRequest): Answer {
        val url = filled(preferences.customHttpUrl().get(), texts, request, encode = true)
        val call = requestTo(url).apply {
            if (!isGet) post(filled(template, texts, request, encode = false).toRequestBody(JSON_BODY))
            preferences.customHttpApiKey().get().takeIf { it.isNotBlank() }
                ?.let { userHeader("Authorization", "Bearer $it") }
            headersOf(preferences.customHttpHeaders().get()).forEach { (name, value) -> userHeader(name, value) }
        }.build()
        return Answer(translationsOf(http.call(this, call), preferences.customHttpPath().get(), texts.size))
    }

    companion object {
        const val ID = 10L

        private const val TEXTS = "{texts}"

        // Android refuses a bare brace in a regex
        private val PLACEHOLDER = Regex("""\{(?:texts|text|source|target)\}""")

        /**
         * [template] with its placeholders filled: `{texts}` as a JSON array of every text, `{text}` as the first one
         * as a JSON string, `{source}` and `{target}`; each is URL-encoded instead where [encode], for an address. In
         * one pass, so a placeholder's name inside a text is never filled in turn.
         */
        internal fun filled(
            template: String,
            texts: List<String>,
            request: TranslationRequest,
            encode: Boolean,
        ): String {
            fun value(raw: String, json: String) = if (encode) URLEncoder.encode(raw, "UTF-8") else json
            val first = texts.firstOrNull().orEmpty()
            return PLACEHOLDER.replace(template) {
                when (it.value) {
                    TEXTS -> value(texts.joinToString("\n"), engineJson.encodeToString(texts))
                    "{text}" -> value(first, engineJson.encodeToString(first))
                    "{source}" -> value(request.from, request.from)
                    else -> value(request.to, request.to)
                }
            }
        }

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
