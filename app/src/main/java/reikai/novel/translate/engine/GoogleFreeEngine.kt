package reikai.novel.translate.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import tachiyomi.i18n.MR

/**
 * Google Translate's public web endpoint, which needs no key (as IReader's `GoogleTranslateFree` uses it). It is not
 * a documented API, so Google may slow or stop it without notice. It takes one text a request, so a batch goes as
 * its texts joined by line breaks and comes back split by them; a count that differs is retried a text at a time.
 * Plain text only: the kernel's tags would come back translated, so the units go through its fallback.
 */
class GoogleFreeEngine(http: TranslationHttp) : NetworkTranslationEngine(http) {

    override val id = ID
    override val name = "Google Translate (free)"
    override val requiresApiKey = false
    override val tags = TagHandling.NONE
    override val maxBatchCount = 20
    override val maxBatchChars = 4_000

    override fun settings() = listOf(EngineSetting.Note(MR.strings.pref_translation_google_free_note))

    override suspend fun send(texts: List<String>, request: TranslationRequest): Answer {
        val url = URL.toHttpUrl().newBuilder()
            .addQueryParameter("client", "gtx")
            .addQueryParameter("sl", request.from)
            .addQueryParameter("tl", request.to)
            .addQueryParameter("dt", "t")
            .build()
        // A form body, since a long text would overflow a query string
        val body = FormBody.Builder().add("q", texts.joinToString(SEPARATOR)).build()
        return answerOf(http.call(this, Request.Builder().url(url).post(body).build()))
    }

    companion object {
        const val ID = 9L

        private const val URL = "https://translate.googleapis.com/translate_a/single"
        private const val SEPARATOR = "\n"

        /** The answer's sentences joined back into the text sent, then split where its texts were joined. */
        internal fun answerOf(body: String): Answer {
            val answer = engineJson.parseToJsonElement(body).jsonArray
            val sentences = requireNotNull(answer.firstOrNull() as? JsonArray) { "No sentences in the answer" }
            val joined = sentences.joinToString("") { (it as? JsonArray)?.firstOrNull()?.stringOrNull().orEmpty() }
            return Answer(joined.split(SEPARATOR), detected = answer.getOrNull(2)?.stringOrNull())
        }
    }
}
