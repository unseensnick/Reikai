package reikai.data.track

import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.komga.KomgaApi
import eu.kanade.tachiyomi.data.track.komga.komgaUrl
import eu.kanade.tachiyomi.source.online.HttpSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.Headers.Companion.headersOf
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Test

class KomgaSourceTest {

    private val requests = mutableListOf<Request>()
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests += request
        val body = when {
            request.method == "PUT" -> ""
            request.url.encodedPath.endsWith("tachiyomi") ->
                """
                {"booksCount":3,"booksReadCount":2,"booksUnreadCount":1,
                 "booksInProgressCount":0,"lastReadContinuousIndex":2}
            """
            else ->
                """
                {"id":"1","name":"List","bookIds":[],"createdDate":"","lastModifiedDate":"","filtered":false}
            """
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(200).message("OK").body(body.toResponseBody()).build()
    }.build()
    private val source = mockk<HttpSource> {
        every { baseUrl } returns "https://current.invalid/books/"
        every { headers } returns headersOf("X-Source", "sample", "User-Agent", "extension")
        every { client } returns http
    }

    @Test
    fun `a progress write and both reads use the installed source after a server move`() = runTest {
        val track = Track.create(6L).apply {
            tracking_url = "https://previous.invalid/api/old/api/v1/readlists/1"
            last_chapter_read = 2.5
        }

        val refreshed = KomgaApi(6L, Json).updateProgress(source, track)

        val url = "https://current.invalid/books/api/v1/readlists/1"
        val progress = "$url/read-progress/tachiyomi"
        requests.map { it.url.toString() } shouldBe listOf(progress, url, progress)
        requests.map { it.method } shouldBe listOf("PUT", "GET", "GET")
        for (request in requests) {
            request.header("X-Source") shouldBe "sample"
            request.headers.values("User-Agent") shouldBe listOf(REIKAI_TRACKER_USER_AGENT)
        }
        Buffer().apply { requests.first().body!!.writeTo(this) }.readUtf8() shouldBe """{"lastBookRead":2}"""
        refreshed.tracking_url shouldBe url
    }

    @Test
    fun `a stored link without an API path cannot send a request`() {
        val invalid =
            listOf("/books", "/api/other", "/api/v1/series/../1", "/?x=/api/v1/series/1", "/api/v1/series/1#x")
        for (path in invalid) {
            shouldThrow<IllegalArgumentException> { source.komgaUrl("https://previous.invalid$path") }
        }
        requests.size shouldBe 0
    }
}
