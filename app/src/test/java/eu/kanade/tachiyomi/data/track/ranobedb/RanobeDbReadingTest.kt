package eu.kanade.tachiyomi.data.track.ranobedb

import android.os.SystemClock
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.ranobedb.dto.RDBSeriesListEntry
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import mihon.app.di.AppBindings
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import reikai.data.track.trackerTestDependencies
import reikai.domain.track.ChapterPushOutcome
import reikai.domain.track.canReportChapter
import reikai.domain.track.novelTrackingQueue
import reikai.domain.track.pushToStoredRow
import reikai.domain.track.queueThenPush
import reikai.presentation.recents.EmittingPreferenceStore

class RanobeDbReadingTest {

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `the queue records reading locally and sends only an opted-in status change`(enabled: Boolean) = runTest {
        val json = AppBindings.providesJson()
        val writes = mutableListOf<RDBSeriesListEntry>()
        val offline = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            if (request.method == "PUT") {
                val bytes = Buffer()
                checkNotNull(request.body).writeTo(bytes)
                writes += json.decodeFromString<RDBSeriesListEntry>(bytes.readUtf8())
            }
            val body = """{"series":{"id":3,"title":"Series","c_num_books":15}}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val network = mockk<NetworkHelper> { every { client } returns offline }
        val dependencies = trackerTestDependencies(network, EmittingPreferenceStore())
        dependencies.trackPreferences.ranobeDbSyncWhileReading.set(enabled)
        val service = RanobeDb(dependencies, json)
        val queue = novelTrackingQueue()
        var row = Track.create(service.id).apply {
            id = 1L
            remote_id = 3L
            title = "Series"
            status = RanobeDb.PLAN_TO_READ
        }

        // The network rate limiter reads this Android clock.
        mockkStatic(SystemClock::class)
        try {
            every { SystemClock.elapsedRealtime() } returns 0L
            for (chapter in listOf(574.0, 575.0)) {
                val _ = queueThenPush(
                    tracks = { listOf(row to service) },
                    toDbTrack = { it },
                    chapterNumber = chapter,
                    queue = queue,
                    alternatives = { emptyList() },
                    stale = { _, _ -> false },
                    recheck = {},
                    setupJob = {},
                ) { _, _ ->
                    service.pushToStoredRow(row, queue, reread = { row }, save = { row = it }, stale = { false })
                    ChapterPushOutcome(emptyList())
                }
            }
        } finally {
            unmockkStatic(SystemClock::class)
        }

        row.last_chapter_read shouldBe 575.0
        row.status shouldBe RanobeDb.READING
        service.canReportChapter(575.0) shouldBe false
        writes.map { it.readingStatus } shouldBe if (enabled) listOf("Reading") else emptyList()
        writes.mapNotNull { it.volumesRead } shouldBe emptyList()
    }
}
