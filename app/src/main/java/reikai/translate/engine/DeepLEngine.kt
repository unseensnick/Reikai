// Ported from Tsundoku (tsundoku d73638cd0, Apache-2.0), app/.../translation/engine/DeepLTranslateEngine.kt,
// onto the shared HTTP layer, with DeepL's XML tag handling carrying the kernel's tags.
package reikai.translate.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.FormBody
import okhttp3.Request
import reikai.domain.translate.TranslationPreferences

class DeepLEngine(http: TranslationHttp, private val preferences: TranslationPreferences) : NetworkTranslationEngine(
    http,
) {

    override val id = ID
    override val name = "DeepL"
    override val requiresApiKey = true
    override val credentials get() = Credentials(key = preferences.deepLApiKey().get())
    override val tags = TagHandling.XML
    override val maxBatchCount = 50
    override val maxBatchChars = 100_000

    override fun isConfigured() = preferences.deepLApiKey().get().isNotBlank()

    override fun settings() = listOf(EngineSetting.Key(preferences.deepLApiKey()))

    @Serializable
    private class Response(val translations: List<Translation>)

    @Serializable
    private class Translation(val text: String, @SerialName("detected_source_language") val detected: String? = null)

    override suspend fun send(texts: List<String>, request: TranslationRequest): Answer {
        val key = preferences.deepLApiKey().get()
        val body = FormBody.Builder().apply {
            texts.forEach { add("text", it) }
            add("target_lang", targetCode(request.to))
            if (request.from != "auto") add("source_lang", request.from.substringBefore('-').uppercase())
            add("tag_handling", "xml")
        }.build()
        // A free key ends in ":fx" and has its own host
        val host = if (key.endsWith(":fx")) "https://api-free.deepl.com" else "https://api.deepl.com"
        val call = Request.Builder().url(
            "$host/v2/translate",
        ).post(body).header("Authorization", "DeepL-Auth-Key $key").build()
        val response = engineJson.decodeFromString<Response>(http.call(this, call))
        return Answer(response.translations.map { it.text }, response.translations.firstOrNull()?.detected?.lowercase())
    }

    companion object {
        const val ID = 6L

        /** DeepL takes English and Portuguese only as a variant, and Chinese scripts by name. */
        fun targetCode(language: String): String = when (language.lowercase()) {
            "en" -> "EN-US"
            "pt" -> "PT-BR"
            "zh-hant", "zh-tw", "zh-hk" -> "ZH-HANT"
            "zh", "zh-hans", "zh-cn" -> "ZH-HANS"
            else -> language.substringBefore('-').uppercase()
        }
    }
}
