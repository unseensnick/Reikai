package reikai.translate.engine

import kotlinx.serialization.SerializationException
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
 * [message] without what the user typed for this engine beyond its host: any part of its address, its key and its
 * headers' values, as typed or encoded, since a server's own words can quote the request.
 */
internal fun TranslationEngine.withoutTyped(message: String): String {
    val typed = credentials.let { partsOf(it.address) + it.key + it.headerValues }
    return typed.flatMap(::spellings).filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }
        .fold(message) { text, part ->
            // A short part (v1, api) is a word of its own, or it would be cut out of the middle of others
            val (before, after) = if (part.length < SHORT) "(?<![\\p{L}\\p{N}])" to "(?![\\p{L}\\p{N}])" else "" to ""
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

// Read as text, so one no request can be sent to is cut up too. Android refuses a closing brace left bare
private val DELIMITER = Regex("""[/\\?#&=]|\{(?:texts?|source|target)\}""")

private fun partsOf(address: String): List<String> {
    val rest = address.trim().substringAfter("://")
    val authority = rest.takeWhile { it !in "/\\?#" }
    val user = authority.substringBeforeLast('@', "")
    return user.split(':') + rest.drop(authority.length).split(DELIMITER)
}

private fun spellings(part: String): List<String> {
    val plain = runCatching { URLDecoder.decode(part.replace("+", "%2B"), "UTF-8") }.getOrDefault(part)
    val encoded = listOf(part, plain).map { URLEncoder.encode(it, "UTF-8") }
    return listOf(part, plain) + encoded + encoded.map { it.replace("+", "%20") }
}
