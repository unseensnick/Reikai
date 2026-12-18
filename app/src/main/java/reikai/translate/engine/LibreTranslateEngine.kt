// Ported from Tsundoku (tsundoku d73638cd0, Apache-2.0), app/.../translation/engine/LibreTranslateEngine.kt,
// onto the shared HTTP layer, sending the kernel's tags in LibreTranslate's HTML format.
package reikai.translate.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import reikai.domain.translate.TranslationPreferences

class LibreTranslateEngine(http: TranslationHttp, private val preferences: TranslationPreferences) :
    NetworkTranslationEngine(http) {

    override val id = ID
    override val name = "LibreTranslate"
    override val requiresApiKey = false
    override val tags = TagHandling.HTML
    override val maxBatchCount = 50
    override val maxBatchChars = 20_000

    override fun isConfigured() = preferences.libreTranslateUrl().get().isNotBlank()

    // Its key is optional: a server of the user's own needs none, libretranslate.com bills one
    override val credentials get() = Credentials(
        key = preferences.libreTranslateApiKey().get(),
        address = preferences.libreTranslateUrl().get(),
    )

    override fun settings() = listOf(
        EngineSetting.Address(preferences.libreTranslateUrl()),
        EngineSetting.Key(preferences.libreTranslateApiKey()),
    )

    // The server decides the answers, so another one misses what this one gave
    override val cacheKey get() = "$id:${preferences.libreTranslateUrl().get()}"

    @Serializable
    private class Body(
        val q: List<String>,
        val source: String,
        val target: String,
        val format: String = "html",
        @SerialName("api_key") val apiKey: String? = null,
    )

    @Serializable
    private class Response(val translatedText: JsonElement)

    override suspend fun send(texts: List<String>, request: TranslationRequest): Answer {
        val key = preferences.libreTranslateApiKey().get().takeIf { it.isNotBlank() }
        val body = engineJson.encodeToString(Body(texts, request.from, request.to, apiKey = key))
        val call = Request.Builder()
            .url(preferences.libreTranslateUrl().get())
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        // One text comes back as a string, several as an array
        val answer = engineJson.decodeFromString<Response>(http.call(this, call)).translatedText
        return Answer((answer as? JsonArray)?.map { it.answerText() } ?: listOf(answer.answerText()))
    }

    companion object {
        const val ID = 1L
    }
}
