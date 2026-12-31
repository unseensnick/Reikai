package reikai.data.novel

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.Flow
import logcat.LogPriority
import reikai.data.readInChunks
import reikai.domain.novel.NovelTrackRepository
import reikai.domain.novel.model.NovelTrack
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.Database
import tachiyomi.data.subscribeToList
import tachiyomi.domain.track.model.TrackDate

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class NovelTrackRepositoryImpl(
    private val database: Database,
) : NovelTrackRepository {

    override suspend fun getTrackById(id: Long): NovelTrack? =
        database.novel_tracksQueries.getTrackById(id, ::mapNovelTrack).awaitAsOneOrNull()

    override suspend fun getTracksByNovelId(novelId: Long): List<NovelTrack> =
        database.novel_tracksQueries.getTracksByNovelId(novelId, ::mapNovelTrack).awaitAsList()

    override suspend fun getTracksByNovelIds(novelIds: List<Long>): Map<Long, List<NovelTrack>> =
        readInChunks(novelIds) { database.novel_tracksQueries.getTracksByNovelIds(it, ::mapNovelTrack).awaitAsList() }
            .groupBy { it.novelId }

    override fun getTracksByNovelIdAsFlow(novelId: Long): Flow<List<NovelTrack>> =
        database.novel_tracksQueries.getTracksByNovelId(novelId, ::mapNovelTrack).subscribeToList()

    override suspend fun getTracks(): List<NovelTrack> =
        database.novel_tracksQueries.getTracks(::mapNovelTrack).awaitAsList()

    override fun getTracksAsFlow(): Flow<List<NovelTrack>> =
        database.novel_tracksQueries.getTracks(::mapNovelTrack).subscribeToList()

    override suspend fun delete(novelId: Long, trackerId: Long) {
        try {
            database.novel_tracksQueries.delete(novelId = novelId, syncId = trackerId)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to delete novel track novelId=$novelId syncId=$trackerId" }
        }
    }

    override suspend fun upsert(track: NovelTrack) = upsertAll(listOf(track))

    override suspend fun upsertAll(tracks: List<NovelTrack>): Boolean {
        if (tracks.isEmpty()) return true
        return try {
            // One transaction, matching the manga side: carrying a multi-tracker entry must not be
            // able to land some links and drop others.
            database.transaction {
                tracks.forEach { track ->
                    database.novel_tracksQueries.upsert(
                        novelId = track.novelId,
                        syncId = track.trackerId,
                        remoteId = track.remoteId,
                        libraryId = track.libraryId,
                        title = track.title,
                        lastChapterRead = track.lastChapterRead,
                        totalChapters = track.totalChapters,
                        status = track.status,
                        score = track.score,
                        remoteUrl = track.remoteUrl,
                        startedOn = track.startDate,
                        finishedOn = track.finishDate,
                        private = track.private,
                    )
                }
            }
            true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to upsert ${tracks.size} novel track(s)" }
            false
        }
    }
}

private fun mapNovelTrack(
    id: Long,
    novelId: Long,
    syncId: Long,
    remoteId: Long,
    libraryId: Long?,
    title: String,
    lastChapterRead: Double,
    totalChapters: Long,
    status: Long,
    score: Double,
    remoteUrl: String,
    startDate: TrackDate?,
    finishDate: TrackDate?,
    private: Boolean,
): NovelTrack = NovelTrack(
    id = id,
    novelId = novelId,
    trackerId = syncId,
    remoteId = remoteId,
    libraryId = libraryId,
    title = title,
    lastChapterRead = lastChapterRead,
    totalChapters = totalChapters,
    status = status,
    score = score,
    remoteUrl = remoteUrl,
    startDate = startDate,
    finishDate = finishDate,
    private = private,
)
