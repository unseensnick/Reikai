package mihon.domain.extension.model

import reikai.domain.extension.canonicalizeSigningKey

data class ExtensionStore(
    val indexUrl: String,
    val name: String,
    val badgeLabel: String,
    val signingKey: String,
    val contact: Contact,
    val isLegacy: Boolean,
    val extensionListUrl: String?,
    val iconUrl: String?,
) {
    // RK: compare the fingerprint consistently without rewriting the repo's stored key.
    val canonicalSigningKey: String = canonicalizeSigningKey(signingKey)

    data class Contact(
        val website: String,
        val discord: String?,
    )
}
