package reikai.translate.engine

import eu.kanade.tachiyomi.util.lang.Hash
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Where an engine's requests may carry a credential: the key typed for it, the names of headers it sends, its address
 * and its request body. An engine declares these rather than whether it charges, so one rule decides that for all.
 */
data class Credentials(
    val key: String = "",
    val headers: List<String> = emptyList(),
    val address: String = "",
    val body: String = "",
    /** The header values sent: they say whose account pays, never whether it charges, so only [Spending.payee] reads them. */
    val headerValues: List<String> = emptyList(),
    /** The user said the service charges, for a key the rule cannot see (in a path, under an unusual name). */
    val declared: Boolean = false,
) {
    companion object {
        val NONE = Credentials()
    }
}

/** Whether a request may cost the user money, written once for every engine. */
object Spending {

    /**
     * An engine on the network that needs a key, or sends a credential anywhere it can carry one, may bill: a server
     * of the user's own needs none, so a credential is what says the service behind it is a paid one.
     */
    fun charges(engine: TranslationEngine): Boolean =
        !engine.isOffline &&
            (engine.requiresApiKey || engine.credentials.declared || sendsCredential(engine.credentials))

    /**
     * Who [engine] pays, as consent is bound to it: the engine, the account its key opens and the model, with the
     * address and the thinking asked for, all its [TranslationEngine.cacheKey] holds. The key is digested, never
     * stored; a change to any of them asks again.
     */
    fun payee(engine: TranslationEngine): String =
        "${engine.id}:" + Hash.sha256(
            (listOf(engine.cacheKey, engine.credentials.key) + engine.credentials.headerValues).joinToString("\u0000"),
        ).take(PAYEE_DIGEST)

    /**
     * Whether [engine] may be sent the same work again after an answer that could not be used: an engine that charges
     * never is without a tap, since the second answer is paid for as the first was.
     */
    fun mayAskAgain(engine: TranslationEngine): Boolean = !engine.chargesPerUse

    /** Whether the rule finds a credential in what [engine] sends, so its own switch shows on whatever it says. */
    fun findsCredential(engine: TranslationEngine): Boolean = sendsCredential(engine.credentials)

    private fun sendsCredential(credentials: Credentials) = credentials.key.isNotBlank() ||
        credentials.headers.any(::isCredential) ||
        addressCarries(credentials.address) ||
        FIELD.findAll(credentials.body).any { isCredential(it.groupValues[1]) }

    // Whole words of the name (x-api-key, apiKey, access_token), so a model setting such as max_tokens is no credential
    private fun isCredential(name: String) = WORD_BREAK.split(name).any { it.lowercase() in CREDENTIAL_WORDS }

    // Decides only whether it charges; what of an address may be on show is [shownAddress]'s
    private fun addressCarries(address: String) =
        address.toHttpUrlOrNull()?.queryParameterNames?.any(::isCredential) ?: false

    private const val PAYEE_DIGEST = 16

    private val WORD_BREAK = Regex("""[^A-Za-z]+|(?<=[a-z])(?=[A-Z])""")
    private val CREDENTIAL_WORDS = setOf(
        "auth", "authorization", "key", "apikey", "token", "secret", "password", "cookie", "signature", "sig",
        "credential", "credentials",
    )

    // A JSON field's name, as a request template writes it
    private val FIELD = Regex(""""([^"]+)"\s*:""")
}
