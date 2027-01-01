package reikai.data.track

import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.suwayomi.SuwayomiApi
import eu.kanade.tachiyomi.source.online.HttpSource
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.domain.chapter.model.Chapter

class SuwayomiProgressTest {

    private lateinit var marked: JsonObject
    private var progress = 0.0

    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val body = Buffer().apply { request.body!!.writeTo(this) }.readUtf8()
        val operation = Json.parseToJsonElement(body).jsonObject
        val result = when (operation.getValue("operationName").jsonPrimitive.content) {
            "SuwayomiGetMangaUnreadChapters" -> {
                val number = operation.getValue("variables").jsonObject.getValue("chapterNumber")
                progress = number.jsonPrimitive.content.toFloat().toString().toDouble()
                """{"chapters":{"nodes":[{"id":7,"chapterNumber":45},{"id":8,"chapterNumber":$progress}]}}"""
            }
            "SuwayomiMarkChaptersRead", "SuwayomiMarkAndDeleteChapters" -> {
                marked = operation.getValue("variables").jsonObject
                """{"updateChapters":{"__typename":"UpdateChaptersPayload"},
                   "deleteDownloadedChapters":{"__typename":"DeleteDownloadedChaptersPayload"}}"""
            }
            "SuwayomiUpdateMangaProgress" -> """{"trackProgress":{"__typename":"TrackProgressPayload"}}"""
            "SuwayomiGetManga" ->
                """{"manga":{"__typename":"MangaType","id":1,"title":"Series","description":"","status":"ONGOING",
                   "thumbnailUrl":"","url":"1","chapters":{"totalCount":46},
                   "latestReadChapter":{"chapterNumber":$progress},"unreadCount":0}}"""
            else -> error("Unexpected operation")
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(200).message("OK").body("""{"data":$result}""".toResponseBody("application/json".toMediaType()))
            .build()
    }.build()

    @ParameterizedTest
    @CsvSource("true, [8], 46", "false,, 46", "true, [8], 46.5", "false,, 46.1")
    fun `advancing past an unread download never deletes it`(
        delete: Boolean,
        downloads: String?,
        number: Double,
    ) = runTest {
        val local = listOf(
            Chapter.create().copy(chapterNumber = 45.0, read = false, memo = buildJsonObject { put("id", 7) }),
            Chapter.create().copy(chapterNumber = number, read = true, memo = buildJsonObject { put("id", 8) }),
        )

        val updated = updateProgress(local, number, delete)

        updated?.last_chapter_read shouldBe number
        marked.getValue("chapters").toString() shouldBe "[7,8]"
        marked["downloads"]?.toString() shouldBe downloads
    }

    /** Only the server id ties a local read to a download, so one that is missing or held twice proves nothing. */
    @ParameterizedTest
    @MethodSource("unprovenReads")
    fun `a read whose server id is missing or held twice keeps its download`(unproven: List<Chapter>) = runTest {
        val proven = Chapter.create().copy(read = true, memo = buildJsonObject { put("id", 8) })

        val _ = updateProgress(unproven + proven, number = 46.0, delete = true)

        marked["downloads"]?.toString() shouldBe "[8]"
    }

    private suspend fun updateProgress(local: List<Chapter>, number: Double, delete: Boolean): Track? {
        val source = mockk<HttpSource> {
            every { baseUrl } returns "https://server.invalid"
            every { client } returns http
        }
        val api = SuwayomiApi(
            9L,
            mockk<tachiyomi.domain.source.service.SourceManager> {
                coEvery { this@mockk.get(any<Long>()) } returns
                    source
            },
            mockk { coEvery { getChapterByMangaId(2L) } returns local },
        )
        val track = Track.create(9L).apply {
            manga_id = 2L
            remote_id = 1L
            last_chapter_read = number
        }
        return api.updateProgress(track, delete)
    }

    companion object {
        /** What the device can hold for the server's chapter 7: a row from before the id was kept, or two rows. */
        @JvmStatic
        fun unprovenReads() = listOf(
            listOf(Chapter.create().copy(read = true)),
            List(2) { Chapter.create().copy(read = true, memo = buildJsonObject { put("id", 7) }) },
        )
    }
}
