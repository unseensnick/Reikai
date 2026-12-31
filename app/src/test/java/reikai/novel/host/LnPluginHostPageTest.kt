package reikai.novel.host

import android.content.Context
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test
import reikai.util.messagesLogged
import reikai.util.testAppScope

/**
 * A page that fails must reach the caller as a failure: the page walk counts an empty page as walked and
 * moves its mark past it. The JVM has no QuickJS, so a call to a plugin that is not loaded stands in for a
 * plugin whose parsePage rejects; both fail inside the host's call.
 */
class LnPluginHostPageTest {

    private val host = LnPluginHost(
        testAppScope(),
        mockk<Context> { every { applicationContext } returns this },
        mockk<NetworkHelper> { every { client } returns OkHttpClient() },
        mockk(relaxed = true),
    )

    // Whoever asked for the load logs or shows its error, so the host logging it too wrote every one twice.
    @Test
    fun `a script that cannot be read is left for its caller to report`() {
        messagesLogged {
            runTest { shouldThrow<Throwable> { host.inspectPlugin("script") } }
        } shouldBe emptyList<String>()
    }

    @Test
    fun `a page whose call fails throws rather than reading as an empty page`() {
        val logged = messagesLogged {
            runTest {
                shouldThrow<LnPluginException> { host.parsePage("novelbin", "https://private-address", "2") }
            }
        }.single()

        logged shouldContain "plugin=novelbin"
        logged shouldContain "method=parsePage"
        logged shouldContain "phase=lookup"
        logged shouldNotContain "private-"
    }
}
