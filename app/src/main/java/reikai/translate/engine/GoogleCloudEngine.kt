// Ported from Tsundoku (tsundoku d73638cd0, Apache-2.0), app/.../translation/engine/GoogleTranslateEngine.kt,
// onto the shared HTTP layer, sending the kernel's tags in Google's HTML format.
package reikai.translate.engine

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import reikai.domain.translate.TranslationPreferences

class GoogleCloudEngine(http: TranslationHttp, private val preferences: TranslationPreferences) :
    NetworkTranslationEngine(http) {

    override val id = ID
    override val name = NAME
    override val requiresApiKey = true
    override val credentials get() = Credentials(key = preferences.googleApiKey().get())
    override val tags = TagHandling.HTML
    override val maxBatchCount = 128
    override val maxBatchChars = 25_000

    override fun isConfigured() = preferences.googleApiKey().get().isNotBlank()

    override fun settings() = listOf(EngineSetting.Key(preferences.googleApiKey()))

    @Serializable
    private class Body(val q: List<String>, val target: String, val source: String? = null, val format: String = "html")

    @Serializable
    private class Response(val data: Data)

    @Serializable
    private class Data(val translations: List<Translation>)

    @Serializable
    private class Translation(val translatedText: String, val detectedSourceLanguage: String? = null)

    override suspend fun send(texts: List<String>, request: TranslationRequest): Answer {
        val body = engineJson.encodeToString(Body(texts, request.to, request.from.takeIf { it != "auto" }))
        // In a header, which verbose network logs redact, rather than the URL they print whole
        val call = Request.Builder().url(URL).header(KEY_HEADER, preferences.googleApiKey().get())
            .post(body.toRequestBody("application/json".toMediaType())).build()
        val translations = engineJson.decodeFromString<Response>(http.call(this, call)).data.translations
        return Answer(translations.map { it.translatedText }, translations.firstOrNull()?.detectedSourceLanguage)
    }

    companion object {
        const val ID = 7L
        const val NAME = "Google Cloud Translation"

        /** What its answers are credited as wherever they show, as Google's attribution terms ask. */
        const val CREDIT = "Google Translate"
        const val URL = "https://translation.googleapis.com/language/translate/v2"

        // Redacted by name in NetworkHelper's verbose logging
        const val KEY_HEADER = "X-Goog-Api-Key"
    }
}
