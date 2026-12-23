package reikai.domain.extension

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class RepoNameFromAddressTest {

    @Test
    fun `a GitHub raw address names its owner`() {
        repoNameFromAddress("https://raw.githubusercontent.com/owner/repo/main/index.json") shouldBe
            ("owner" to "https://github.com/owner/repo")
    }

    @Test
    fun `a Forgejo raw address names the repo and links it, port included`() {
        repoNameFromAddress("https://git.example.com:8443/owner/my-plugins/raw/branch/plugins/v3/index.json") shouldBe
            ("my-plugins" to "https://git.example.com:8443/owner/my-plugins")
    }

    @Test
    fun `any other address names its host`() {
        listOf(
            "https://example.com/index.json",
            "https://example.com/owner/repo/raw/files/v3/index.json",
        ).forEach { repoNameFromAddress(it) shouldBe ("example.com" to "https://example.com") }
    }

    @Test
    fun `text that is no address names itself`() {
        repoNameFromAddress("not an address") shouldBe ("not an address" to null)
    }
}
