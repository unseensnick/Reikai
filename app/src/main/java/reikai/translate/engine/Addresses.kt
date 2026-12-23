package reikai.translate.engine

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import reikai.translate.engine.TranslationResult.ErrorCode
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * The part of a typed [address] that may be on show: its scheme, host and port, null where it is no address a request
 * can be sent to. A key may sit anywhere else in it, under any name, so what is left out is never guessed at.
 */
internal fun shownAddress(address: String): String? = address.toHttpUrlOrNull()?.newBuilder()
    ?.username("")?.password("")?.encodedPath("/")?.query(null)?.fragment(null)
    ?.build()?.toString()?.removeSuffix("/")

/** A request to [address]; OkHttp refuses one it cannot read with a message quoting it, so this names no part of it. */
internal fun requestTo(address: String): Request.Builder = Request.Builder().url(
    address.toHttpUrlOrNull()
        ?: throw TranslationFailure("The server address is not a web address", ErrorCode.UNKNOWN),
)

/**
 * [message] without what the user typed for this engine beyond its host, as typed or encoded, since a server's own
 * words can quote the request: its address but for the app's own part of it and its parameters' names, its key, and
 * the values of its headers and request template.
 */
internal fun TranslationEngine.withoutTyped(message: String): String {
    val own = settings().filterIsInstance<EngineSetting.Address>().flatMap { it.own }.flatMap(::typedIn).toSet()
    val typed = credentials.let {
        typedIn(it.address) - own + (it.headerValues + it.key).flatMap(::wordsIn) + valuesIn(it.body)
    }
    return typed.flatMap(::spellings).filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }
        .fold(message) { text, part ->
            // One that may be a word (api, translate) is looked for as one, or it would be cut out of the middle of others
            val word = part.length < SHORT || part.all(Char::isLetter)
            val (before, after) = if (word) WORD_START to WORD_END else "" to ""
            text.replace(Regex(before + Regex.escape(part) + after, RegexOption.IGNORE_CASE), "…")
        }
}

/**
 * What Settings shows of [e], [withoutTyped]. An answer that is no JSON is not quoted: the parser cuts it to a window
 * that may begin or end inside a key.
 */
internal fun TranslationEngine.wordsOf(e: Throwable): String =
    if (e is SerializationException) {
        "$name gave an unreadable answer"
    } else {
        withoutTyped(e.message ?: e.javaClass.simpleName)
    }

private const val SHORT = 4

// Not inside another word; the letter an encoded or escaped character ends in (%2F, \n) belongs to no word
private const val WORD_START = """(?:(?<![\p{L}\p{N}])|(?<=%[0-9A-Fa-f]{2})|(?<=\\[nrt]))"""
private const val WORD_END = """(?![\p{L}\p{N}])"""

private val DELIMITER = Regex("""[/\\?#&]""")

// Android refuses a closing brace left bare
private val PLACEHOLDER = Regex("""\{(?:texts?|source|target)\}""")
private val WORD_BREAK = Regex("""[\s=;,:&"'<>()\[\]\{\}]+""")

// Read as text, so an address no request can be sent to is cut up too
private fun typedIn(address: String): List<String> {
    val rest = address.trim().substringAfter("://")
    val authority = rest.takeWhile { it !in "/\\?#" }
    val path = rest.drop(authority.length).takeWhile { it !in "?#" }
    val query = rest.drop(authority.length + path.length)
    // A parameter's name is no secret, unless the name is all there is
    val values = query.split(DELIMITER).map { it.substringAfter('=').ifEmpty { it.removeSuffix("=") } }
    return (values + path.split(DELIMITER) + authority.substringBeforeLast('@', "")).flatMap(::wordsIn)
}

// [value] whole and by its words, as a server may quote a key without the scheme word (Bearer) before it
private fun wordsIn(value: String): List<String> =
    listOf(value, decoded(value)).flatMap { it.split(PLACEHOLDER) }.flatMap { listOf(it) + it.split(WORD_BREAK) }

// The strings a request template holds, its placeholders filled with nothing; every word of one that is no JSON
private fun valuesIn(template: String): List<String> {
    val blank = CustomHttpEngine.filled(template, emptyList(), TranslationRequest(emptyList(), "", ""), encode = false)
    val json = runCatching { engineJson.parseToJsonElement(blank) }.getOrNull() ?: return wordsIn(template)
    return stringsIn(json).flatMap(::wordsIn)
}

private fun stringsIn(json: JsonElement): List<String> = when (json) {
    is JsonObject -> json.values.flatMap(::stringsIn)
    is JsonArray -> json.flatMap(::stringsIn)
    is JsonPrimitive -> listOf(json.content).filter { json.isString }
}

private fun decoded(part: String) =
    runCatching { URLDecoder.decode(part.replace("+", "%2B"), "UTF-8") }.getOrDefault(part)

private fun spellings(part: String): List<String> {
    val plain = decoded(part)
    val encoded = listOf(part, plain).map { URLEncoder.encode(it, "UTF-8") }
    return listOf(part, plain) + encoded + encoded.map { it.replace("+", "%20") }
}
