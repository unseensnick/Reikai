package reikai.data.track

import eu.kanade.tachiyomi.data.track.kitsu.KitsuApi
import eu.kanade.tachiyomi.data.track.kitsu.KitsuInterceptor
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.io.IOException
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
class KitsuRequestLimitTest {

    @Test
    fun `eight requests fill the authenticated client's fifteen second window`() {
        val builder = OkHttpClient.Builder()
        val client = mockk<OkHttpClient> { every { newBuilder() } returns builder }
        val auth = mockk<KitsuInterceptor>()
        val _ = KitsuApi(3L, client, auth, Json)
        val interceptors = builder.build().interceptors
        interceptors.first() shouldBe auth
        val limiter = interceptors.drop(1).single()

        val request = Request.Builder().url("https://example.invalid/").build()
        val response = mockk<Response> { every { networkResponse } returns mockk() }
        val call = mockk<Call> { every { isCanceled() } returns false }
        val chain = mockk<Interceptor.Chain> {
            every { call() } returns call
            every { request() } returns request
            every { proceed(request) } returns response
        }

        repeat(8) {
            every { call.isCanceled() } returnsMany listOf(false, true)
            limiter.intercept(chain) shouldBe response
        }
        ShadowSystemClock.advanceBy(Duration.ofMillis(14_999))
        // Cancel at the point where the ninth request would wait, so the test never sleeps.
        every { call.isCanceled() } returnsMany listOf(false, true)
        shouldThrow<IOException> { limiter.intercept(chain) }
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        every { call.isCanceled() } returnsMany listOf(false, false, true)
        limiter.intercept(chain) shouldBe response
    }
}
