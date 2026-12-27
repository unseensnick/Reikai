package reikai.util

import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.interceptor.CloudflareBypassIOException
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

class FailureLogTest {
    @Test
    fun `a wrapped status stays distinguishable without copying the request`() {
        for (code in listOf(403, 404, 429)) {
            val error =
                CloudflareBypassIOException("private-title HTTP 502", "https://private-path", HttpException(code))
            val text = messagesLogged { logFailure(error) { "Page failed" } }.single()
            text shouldContain "HTTP $code"
            text shouldNotContain "private-"
            text shouldNotContain "HTTP 502"
        }
    }

    @Test
    fun `a direct HTTP error keeps its status and a site cannot fake one through a message`() {
        val logged = messagesLogged {
            logFailure(HttpException(429)) { "Direct" }
            logFailure(IllegalArgumentException("HTTP 403 private-title")) { "Other" }
        }
        logged.size shouldBe 2
        logged.first() shouldContain "HTTP 429"
        logged.last() shouldNotContain "HTTP 403"
        logged.last() shouldNotContain "private-title"
    }
}
