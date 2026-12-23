package reikai.domain.extension

import mihon.domain.extension.model.ExtensionStore
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The signing key of a store that publishes none, which matches no extension's signature. */
const val NO_SIGNING_KEY = "NO_SIGNING_KEY"

private val sha256Fingerprint = Regex("""[0-9A-Fa-f]{64}|[0-9A-Fa-f]{2}([: -])[0-9A-Fa-f]{2}(?:\1[0-9A-Fa-f]{2}){30}""")

/** Only well-formed SHA-256 fingerprints have equivalent spellings. Keep other store keys opaque. */
fun canonicalizeSigningKey(key: String): String {
    val trimmed = key.trim()
    if (!sha256Fingerprint.matches(trimmed)) return key
    return trimmed.filterNot { it == ':' || it == '-' || it == ' ' }.lowercase()
}

/** A store's key as a screen shows it: none for a keyless store. */
fun shownSigningKey(key: String): String? = key.takeUnless { it == NO_SIGNING_KEY }

val ExtensionStore.hasSigningKey: Boolean get() = shownSigningKey(signingKey) != null

/** The keys an apk from these stores can be signed with; a keyless store adds none. */
val Collection<ExtensionStore>.signingKeys: Set<String>
    get() = filter { it.hasSigningKey }.mapTo(HashSet()) { it.canonicalSigningKey }

/**
 * A name and website for a repo that publishes neither: a GitHub raw address names its owner and
 * links the repo, a Forgejo or Gitea one names and links the repo, anything else its host.
 */
fun repoNameFromAddress(url: String): Pair<String, String?> {
    val httpUrl = url.toHttpUrlOrNull() ?: return url to null
    val segments = httpUrl.pathSegments
    return when {
        httpUrl.host == "raw.githubusercontent.com" && segments.size >= 2 ->
            segments[0] to "https://github.com/${segments[0]}/${segments[1]}"
        // <owner>/<repo>/raw/<branch|commit|tag>/<ref>/<file>
        segments.size >= 6 && segments[2] == "raw" && segments[3] in forgejoRefKinds ->
            segments[1] to httpUrl.resolve("/${segments[0]}/${segments[1]}").toString()
        else -> httpUrl.host to "${httpUrl.scheme}://${httpUrl.host}"
    }
}

private val forgejoRefKinds = setOf("branch", "commit", "tag")
