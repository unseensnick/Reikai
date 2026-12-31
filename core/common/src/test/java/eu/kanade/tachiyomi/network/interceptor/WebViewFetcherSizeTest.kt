package eu.kanade.tachiyomi.network.interceptor

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import okhttp3.Interceptor
import okhttp3.Request
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import reikai.network.MAX_REPOSITORY_INDEX_BYTES
import reikai.network.RepositoryIndexTooLargeException
import reikai.network.repositoryIndexRequest
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.LinkedBlockingQueue

/** The page's messages fed straight to the fetch's reader, since the page itself needs a device. */
class WebViewFetcherSizeTest {

    @AfterEach
    fun tearDown() = unmockkAll()

    // The wire cap OkHttp applies to a repository index, which a compressed body must not skip here either.
    @Test
    fun `a compressed repository index declared over the cap is refused at its head`() {
        val inbox = LinkedBlockingQueue(
            listOf(
                """{"id":"1","kind":"head","status":200,"url":"https://repo.example/index.min.json",""" +
                    """"headers":[["content-encoding","gzip"],""" +
                    """["content-length","${MAX_REPOSITORY_INDEX_BYTES + 1}"]]}""",
                """{"id":"1","kind":"end"}""",
            ),
        )

        shouldThrow<RepositoryIndexTooLargeException> {
            collect(repositoryIndexRequest("https://repo.example/index.min.json"), inbox)
        }
    }

    /** A provider being updated throws on the main thread, which closes the app rather than failing the request. */
    @Test
    fun `a WebView that cannot be opened fails the redirect lookup instead of the app`() {
        mockkConstructor(Handler::class)
        every { anyConstructed<Handler>().post(any()) } answers {
            firstArg<Runnable>().run()
            true
        }
        val fetcher = fetcher()
        mockkConstructor(WebView::class)
        every { anyConstructed<WebView>().settings } throws NoClassDefFoundError("provider")
        every { anyConstructed<WebView>().stopLoading() } throws IllegalStateException("closing")
        every { anyConstructed<WebView>().destroy() } returns Unit

        val lookup = WebViewFetcher::class.java.getDeclaredMethod("redirectTarget", Request::class.java)
            .apply { isAccessible = true }
        lookup.invoke(fetcher, Request.Builder().url("https://site.example/a").build()) shouldBe null

        verify(exactly = 1) { anyConstructed<WebView>().destroy() }
    }

    private fun fetcher(): WebViewFetcher {
        mockkStatic(Looper::class)
        every { Looper.getMainLooper() } returns mockk()
        return WebViewFetcher(mockk(relaxed = true)) { false }
    }

    private fun collect(request: Request, inbox: LinkedBlockingQueue<String>): Any? {
        mockkConstructor(Handler::class)
        val fetcher = fetcher()
        val chain = mockk<Interceptor.Chain> { every { call().isCanceled() } returns false }
        val collect = WebViewFetcher::class.java.getDeclaredMethod(
            "collect",
            Interceptor.Chain::class.java,
            Request::class.java,
            String::class.java,
            LinkedBlockingQueue::class.java,
        ).apply { isAccessible = true }
        return try {
            collect.invoke(fetcher, chain, request, "1", inbox)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }
}
