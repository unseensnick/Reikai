package eu.kanade.tachiyomi.util.system

import io.kotest.matchers.shouldBe
import okhttp3.Headers.Companion.headersOf
import org.junit.jupiter.api.Test

class WebViewHeadersTest {

    @Test
    fun `one header spelt two ways is sent once under its first spelling`() {
        val headers = headersOf("User-Agent", "source-ua", "user-agent", "other-ua", "Referer", "https://site/")

        headers.toWebViewHeaders() shouldBe mapOf("User-Agent" to "source-ua", "Referer" to "https://site/")
    }
}
