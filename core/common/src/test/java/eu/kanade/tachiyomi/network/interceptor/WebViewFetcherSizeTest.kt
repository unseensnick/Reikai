package eu.kanade.tachiyomi.network.interceptor

import android.os.Handler
import android.os.Looper
import io.kotest.assertions.throwables.shouldThrow
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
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

    private fun collect(request: Request, inbox: LinkedBlockingQueue<String>): Any? {
        mockkStatic(Looper::class)
        every { Looper.getMainLooper() } returns mockk()
        mockkConstructor(Handler::class)
        val fetcher = WebViewFetcher(mockk(relaxed = true)) { false }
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
