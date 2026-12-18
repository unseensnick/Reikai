package reikai.translate.engine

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
        !engine.isOffline && (engine.requiresApiKey || sendsCredential(engine.credentials))

    /**
     * Whether [engine] may be sent the same work again after an answer that could not be used: an engine that charges
     * never is without a tap, since the second answer is paid for as the first was.
     */
    fun mayAskAgain(engine: TranslationEngine): Boolean = !engine.chargesPerUse

    private fun sendsCredential(credentials: Credentials) = credentials.key.isNotBlank() ||
        credentials.headers.any(::isCredential) ||
        addressCarries(credentials.address) ||
        FIELD.findAll(credentials.body).any { isCredential(it.groupValues[1]) }

    // Whole words of the name (x-api-key, apiKey, access_token), so a model setting such as max_tokens is no credential
    private fun isCredential(name: String) = WORD_BREAK.split(name).any { it.lowercase() in CREDENTIAL_WORDS }

    private fun addressCarries(address: String) =
        address.toHttpUrlOrNull()?.queryParameterNames?.any(::isCredential) ?: false

    private val WORD_BREAK = Regex("""[^A-Za-z]+|(?<=[a-z])(?=[A-Z])""")
    private val CREDENTIAL_WORDS = setOf(
        "auth", "authorization", "key", "apikey", "token", "secret", "password", "cookie", "signature", "sig",
        "credential", "credentials",
    )

    // A JSON field's name, as a request template writes it
    private val FIELD = Regex(""""([^"]+)"\s*:""")
}
