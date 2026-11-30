package reikai.domain.extension

import io.kotest.matchers.shouldBe
import mihon.domain.extension.model.ExtensionStore
import org.junit.jupiter.api.Test

class StoreSigningKeysTest {

    @Test
    fun `a keyless store adds no key an apk could be signed with`() {
        listOf(store(KEY), store(NO_SIGNING_KEY)).signingKeys shouldBe setOf(KEY)
    }

    @Test
    fun `a keyless store shows no key`() {
        shownSigningKey(NO_SIGNING_KEY) shouldBe null
    }

    @Test
    fun `alternate spellings of a fingerprint contribute one signing key`() {
        val digest = "ab".repeat(32)
        val pairs = digest.uppercase().chunked(2)
        val fingerprints = listOf(
            digest,
            digest.uppercase(),
            pairs.joinToString(":"),
            pairs.joinToString("-"),
            pairs.joinToString(" "),
        )

        fingerprints.map(::store).signingKeys shouldBe setOf(digest)
    }

    @Test
    fun `an invalid fingerprint keeps its exact identity`() {
        val digest = "ab".repeat(32)
        val malformed = digest.chunked(2).joinToString(":").replaceFirst(':', '_')

        listOf(store(digest), store(malformed)).signingKeys shouldBe setOf(digest, malformed)
    }

    @Test
    fun `a store's key is shown as it is`() {
        shownSigningKey(KEY) shouldBe KEY
    }

    private fun store(signingKey: String) = ExtensionStore(
        indexUrl = "https://$signingKey.example/index.min.json",
        name = "Store",
        badgeLabel = "",
        signingKey = signingKey,
        contact = ExtensionStore.Contact(website = "", discord = null),
        isLegacy = false,
        extensionListUrl = null,
        iconUrl = null,
    )

    private companion object {
        const val KEY = "abc"
    }
}
