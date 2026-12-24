package reikai.translate.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import tachiyomi.i18n.MR

/**
 * Google Translate's public web endpoint, which needs no key (as IReader's `GoogleTranslateFree` uses it). It is not
 * a documented API, so Google may slow or stop it without notice. It takes one text a request, so a batch goes as
 * its texts joined by line breaks and comes back split by them, and only a text with line breaks of its own goes alone.
 * Plain text only: the kernel's tags would come back translated, so the units go through its fallback.
 */
class GoogleFreeEngine(http: TranslationHttp) : NetworkTranslationEngine(http) {

    override val id = ID
    override val name = NAME
    override val requiresApiKey = false
    override val tags = TagHandling.NONE
    override val batchCount = 20
    override val batchChars = 4_000

    override fun settings() = listOf(EngineSetting.Note(MR.strings.pref_translation_google_free_note))

    override suspend fun send(texts: List<String>, request: TranslationRequest): Answer {
        val (alone, joined) = texts.withIndex().partition { SEPARATOR in it.value }
        val answers = arrayOfNulls<String>(texts.size)
        var broken: TranslationResult.Broken? = null
        (alone.map(::listOf) + listOf(joined)).filter { it.isNotEmpty() }.forEach { group ->
            val answer = ask(group.map { it.value }, request)
            // Of another count, no line says which text it answers, so its texts are left out and the others kept
            if (answer.size == group.size) {
                group.zip(answer) { sent, text -> answers[sent.index] = text }
            } else {
                broken = TranslationResult.Broken.MISCOUNTED
            }
        }
        return Answer(answers.toList(), broken = broken)
    }

    /** [texts] in one request, their translations read by position. */
    private suspend fun ask(texts: List<String>, request: TranslationRequest): List<String> {
        val url = URL.toHttpUrl().newBuilder()
            .addQueryParameter("client", "gtx")
            .addQueryParameter("sl", request.from)
            .addQueryParameter("tl", request.to)
            .addQueryParameter("dt", "t")
            .build()
        // A form body, since a long text would overflow a query string
        val body = FormBody.Builder().add("q", texts.joinToString(SEPARATOR)).build()
        return answerOf(http.call(this, Request.Builder().url(url).post(body).build()), texts.size)
    }

    companion object {
        const val ID = 9L
        const val NAME = "Google Translate (unofficial)"

        private const val URL = "https://translate.googleapis.com/translate_a/single"
        private const val SEPARATOR = "\n"

        /** The answer's sentences joined back into the text sent, then split where its [count] texts were joined. */
        private fun answerOf(body: String, count: Int): List<String> {
            val answer = engineJson.parseToJsonElement(body).jsonArray
            val sentences = requireNotNull(answer.firstOrNull() as? JsonArray) { "No sentences in the answer" }
            val joined = sentences.joinToString("") { (it as? JsonArray)?.firstOrNull()?.stringOrNull().orEmpty() }
            return if (count == 1) listOf(joined) else joined.split(SEPARATOR)
        }
    }
}
