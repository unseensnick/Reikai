// Ported from Tsundoku (tsundoku d73638cd0, Apache-2.0), app/.../translation/engine/GoogleTranslateEngine.kt,
// onto the shared HTTP layer, sending the kernel's tags in Google's HTML format.
package reikai.novel.translate.engine

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import reikai.domain.translate.TranslationPreferences

class GoogleCloudEngine(http: TranslationHttp, private val preferences: TranslationPreferences) :
    NetworkTranslationEngine(http) {

    override val id = ID
    override val name = "Google Cloud Translation"
    override val requiresApiKey = true
    override val tags = TagHandling.HTML
    override val maxBatchCount = 128
    override val maxBatchChars = 25_000

    override fun isConfigured() = preferences.googleApiKey().get().isNotBlank()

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
        val url = URL.toHttpUrl().newBuilder().addQueryParameter("key", preferences.googleApiKey().get()).build()
        val call = Request.Builder().url(url).post(body.toRequestBody("application/json".toMediaType())).build()
        val translations = engineJson.decodeFromString<Response>(http.call(this, call)).data.translations
        return Answer(translations.map { it.translatedText }, translations.firstOrNull()?.detectedSourceLanguage)
    }

    companion object {
        const val ID = 7L
        const val URL = "https://translation.googleapis.com/language/translate/v2"
    }
}
