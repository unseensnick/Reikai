package eu.kanade.tachiyomi.network.interceptor

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Fetches through real WebViews against loopback servers, each port its own origin and so its own page. */
@RunWith(AndroidJUnit4::class)
class WebViewFetcherTest {

    private val fetcher = WebViewFetcher(InstrumentationRegistry.getInstrumentation().targetContext) { false }

    private val client = OkHttpClient.Builder()
        .addInterceptor { chain ->
            when (val outcome = fetcher.fetch(chain, chain.request())) {
                is WebViewFetcher.Outcome.Served -> outcome.response
                is WebViewFetcher.Outcome.Failed -> throw outcome.error
                WebViewFetcher.Outcome.Challenged -> throw IOException("challenged")
            }
        }
        .build()

    @Test
    fun aPageStillOpeningIsNotEvictedForAnotherSite() {
        // One more site than the page cap, all at once. The first sites hold their fetch's answer until the last
        // site's fetch arrives, so every earlier page is still busy when the last one opens and needs a slot.
        val lastFetched = CountDownLatch(1)
        val servers = List(WebViewFetcher.MAX_PAGES + 1) { index ->
            val last = index == WebViewFetcher.MAX_PAGES
            LoopbackServer { line, _ ->
                if (line.startsWith("GET /x ")) {
                    if (last) lastFetched.countDown() else lastFetched.await(60, TimeUnit.SECONDS)
                }
                LoopbackServer.ok("site")
            }
        }
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(servers.size)
        val codes = servers.map { server ->
            pool.submit<Int> {
                start.await()
                runCatching { client.newCall(Request.Builder().url(server.url("x")).build()).execute().use { it.code } }
                    .getOrDefault(-1)
            }
        }
        start.countDown()
        val answered = codes.map { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()
        servers.forEach(LoopbackServer::close)

        assertEquals(List(servers.size) { 200 }, answered)
    }

    @Test
    fun aRedirectThatAnswersOnlyToTheRequestsHeadersIsStillFollowed() {
        val landing = LoopbackServer { _, _ -> LoopbackServer.ok("landed") }
        val keyed = LoopbackServer { _, headers ->
            if (headers.any { it.equals("x-key: secret", ignoreCase = true) }) {
                "HTTP/1.1 302 Found\r\nLocation: ${landing.url("there")}\r\n" +
                    "Content-Length: 0\r\nConnection: close\r\n\r\n"
            } else {
                LoopbackServer.ok("no key")
            }
        }
        val request = Request.Builder().url(keyed.url("here")).header("X-Key", "secret").build()

        val body = client.newCall(request).execute().use { it.body.string() }
        keyed.close()
        landing.close()

        assertEquals("landed", body)
    }
}
