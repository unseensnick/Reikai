package eu.kanade.tachiyomi.data.track.hikka

import eu.kanade.tachiyomi.data.database.models.Track
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import mihon.app.di.AppBindings
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** An update replaces the whole entry, so what Reikai does not track has to be sent back as Hikka holds it. */
@RunWith(RobolectricTestRunner::class)
class HikkaUpdateTest {

    private fun sent(status: Int, held: String): JsonObject {
        var sent = JsonObject(emptyMap())
        val offline = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val put = request.method == "PUT"
            if (put) sent = Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (put) 200 else status).message("")
                .body((if (put) READ else held).toResponseBody("application/json".toMediaType())).build()
        }.build()
        val signedIn = mockk<HikkaInterceptor> {
            every { intercept(any()) } answers { firstArg<Interceptor.Chain>().let { it.proceed(it.request()) } }
        }
        runTest {
            val _ = HikkaApi(1L, offline, signedIn, AppBindings.providesJson()).updateUserManga(
                Track.create(1L).apply {
                    title = "Berserk"
                    tracking_url = "https://hikka.io/manga/berserk-fb9fbd"
                    this.status = Hikka.READING
                    last_chapter_read = 12.0
                },
            )
        }
        return sent
    }

    @Test
    fun `an update keeps the note and the volumes read`() {
        val sent = sent(200, READ)

        listOf(sent["note"], sent["volumes"], sent["chapters"]).map { it.toString() } shouldBe
            listOf("\"Lent to a friend\"", "3", "12")
    }

    @Test
    fun `an entry not on the list yet starts with neither`() {
        val sent = sent(404, "{}")

        listOf(sent["note"], sent["volumes"]).map { it.toString() } shouldBe listOf("\"\"", "0")
    }

    private companion object {
        const val READ = """{"reference":"r","note":"Lent to a friend","updated":1,"created":1,"status":"reading",""" +
            """"chapters":11,"volumes":3,"rereads":0,"score":8}"""
    }
}
