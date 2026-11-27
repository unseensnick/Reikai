package eu.kanade.tachiyomi.util.system

import io.kotest.matchers.shouldBe
import okhttp3.Headers.Companion.headersOf
import org.junit.jupiter.api.Test

class WebViewHeadersTest {

    @Test
    fun `header names are lower-cased with one value per name whatever its spelling`() {
        val headers = headersOf("User-Agent", "source-ua", "user-agent", "other-ua", "Referer", "https://site/")

        headers.toWebViewHeaders() shouldBe mapOf("user-agent" to "source-ua", "referer" to "https://site/")
    }
}
