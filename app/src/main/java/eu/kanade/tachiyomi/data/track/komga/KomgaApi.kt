package eu.kanade.tachiyomi.data.track.komga

import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.parseAs
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import reikai.data.track.REIKAI_TRACKER_USER_AGENT
import tachiyomi.core.common.util.lang.withIOContext

private const val READLIST_API = "/api/v1/readlists"

class KomgaApi(
    private val trackerId: Long,
    private val json: Json,
) {

    private fun HttpSource.trackerHeaders(): Headers = headers.newBuilder()
        .set("User-Agent", REIKAI_TRACKER_USER_AGENT) // RK
        .build()

    suspend fun getTrackSearch(source: HttpSource, storedUrl: String): TrackSearch =
        withIOContext {
            val client = source.client
            val headers = source.trackerHeaders()
            val url = source.komgaUrl(storedUrl)
            val track = with(json) {
                if (url.contains(READLIST_API)) {
                    client.newCall(GET(url, headers))
                        .awaitSuccess()
                        .parseAs<ReadListDto>()
                        .toTrack()
                } else {
                    client.newCall(GET(url, headers))
                        .awaitSuccess()
                        .parseAs<SeriesDto>()
                        .toTrack()
                }
            }

            val progress = client
                .newCall(
                    GET("${url.replace("/api/v1/series/", "/api/v2/series/")}/read-progress/tachiyomi", headers),
                )
                .awaitSuccess().let {
                    with(json) {
                        if (url.contains("/api/v1/series/")) {
                            it.parseAs<ReadProgressV2Dto>()
                        } else {
                            it.parseAs<ReadProgressDto>().toV2()
                        }
                    }
                }

            track.apply {
                cover_url = "$url/thumbnail"
                tracking_url = url
                total_chapters = progress.maxNumberSort.toLong()
                status = when (progress.booksCount) {
                    progress.booksUnreadCount -> Komga.UNREAD
                    progress.booksReadCount -> Komga.COMPLETED
                    else -> Komga.READING
                }
                last_chapter_read = progress.lastReadContinuousNumberSort
            }
        }

    suspend fun updateProgress(source: HttpSource, track: Track): Track = withIOContext {
        val url = source.komgaUrl(track.tracking_url)
        val payload = if (url.contains("/api/v1/series/")) {
            json.encodeToString(ReadProgressUpdateV2Dto(track.last_chapter_read))
        } else {
            json.encodeToString(ReadProgressUpdateDto(track.last_chapter_read.toInt()))
        }
        source.client.newCall(
            Request.Builder()
                .url("${url.replace("/api/v1/series/", "/api/v2/series/")}/read-progress/tachiyomi")
                .headers(source.trackerHeaders())
                .put(payload.toRequestBody("application/json".toMediaType()))
                .build(),
        )
            .awaitSuccess().close()
        getTrackSearch(source, url)
    }

    private fun SeriesDto.toTrack(): TrackSearch = TrackSearch.create(trackerId).also {
        it.title = metadata.title
        it.summary = metadata.summary
        it.publishing_status = metadata.status
    }

    private fun ReadListDto.toTrack(): TrackSearch = TrackSearch.create(trackerId).also {
        it.title = name
    }
}

// A stored absolute URL can refer to an old server. Use the current source's address and credentials.
internal fun HttpSource.komgaUrl(url: String): String =
    baseUrl.trimEnd('/') + requireNotNull(url.komgaPath()) { "Invalid Komga API path" }

// RK --> only forward a known item path to the authenticated source
private val komgaItem = Regex("/api/v1/(?:series|readlists)/[A-Za-z0-9_-]+")

internal fun String.komgaPath(): String? {
    if ('?' in this || '#' in this) return null
    val start = lastIndexOf("/api/")
    return if (start < 0) null else substring(start).takeIf(komgaItem::matches)
}
// RK <--
