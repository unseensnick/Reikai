package reikai.data.novel

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import logcat.LogPriority
import reikai.data.readInChunks
import reikai.domain.backup.MAX_CHAPTER_HISTORY_DURATION_MS
import reikai.domain.novel.NovelHistoryRepository
import reikai.domain.novel.model.NovelHistory
import reikai.domain.novel.model.NovelHistoryUpdate
import reikai.domain.novel.model.NovelHistoryWithRelations
import reikai.domain.readinglog.ReadingActivity
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.Database
import tachiyomi.data.subscribeToList
import tachiyomi.domain.backup.model.RestoredHistory
import kotlin.time.Instant

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class NovelHistoryRepositoryImpl(
    private val database: Database,
    override val activity: ReadingActivity = ReadingActivity(),
) : NovelHistoryRepository {

    override fun getNovelHistory(
        query: String,
        includedCategories: List<Long>,
        excludedCategories: List<Long>,
    ): Flow<List<NovelHistoryWithRelations>> =
        database.novelHistoryViewQueries.novelHistory(
            query = query,
            includedEmpty = includedCategories.isEmpty(),
            includedCategories = includedCategories,
            excludedEmpty = excludedCategories.isEmpty(),
            excludedCategories = excludedCategories,
            mapper = ::mapNovelHistoryWithRelations,
        ).subscribeToList()

    override suspend fun getLastNovelHistory(): NovelHistoryWithRelations? =
        database.novelHistoryViewQueries.getLatestNovelHistory(::mapNovelHistoryWithRelations).awaitAsOneOrNull()

    override suspend fun resetNovelHistory(historyId: Long) {
        try {
            database.novel_historyQueries.resetById(historyId)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to reset novel history id=$historyId" }
        }
    }

    override suspend fun resetNovelHistoryByNovelId(novelId: Long) {
        try {
            // With what is kept for missing local chapters, or their files would bring it back
            database.transaction {
                database.novel_historyQueries.resetByNovelId(novelId)
                database.chapter_tombstoneQueries.resetNovelHistory(novelId)
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to reset novel history for novelId=$novelId" }
        }
    }

    override suspend fun deleteAllNovelHistory(): Boolean =
        try {
            activity.clear {
                database.transaction {
                    database.novel_historyQueries.removeAll()
                    database.reading_sessionQueries.removeAllNovel()
                    database.reading_paceQueries.clearNovelListened()
                    database.chapter_tombstoneQueries.clearNovelHistory().await()
                }
            }
            true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logcat(LogPriority.ERROR, e) { "Failed to clear novel history" }
            false
        }

    override suspend fun deleteResetNovelHistory() {
        // The log and the listened share go first, while the rows still say which chapters they were.
        database.transaction {
            database.reading_sessionQueries.removeNovelOfResetHistory()
            database.reading_paceQueries.clearNovelListenedOfResetHistory()
            database.novel_historyQueries.removeResetHistory()
        }
    }

    override suspend fun upsertNovelHistory(update: NovelHistoryUpdate) {
        try {
            database.novel_historyQueries.upsert(update.chapterId, update.readAt, update.sessionReadDuration)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to upsert novel history chapterId=${update.chapterId}" }
        }
    }

    override suspend fun upsertAllNovelHistory(updates: List<NovelHistoryUpdate>): Boolean = try {
        database.transaction {
            updates.forEach { database.novel_historyQueries.upsert(it.chapterId, it.readAt, it.sessionReadDuration) }
        }
        true
    } catch (e: Exception) {
        logcat(LogPriority.ERROR, e) { "Failed to upsert history on ${updates.size} novel chapters" }
        false
    }

    override suspend fun getHistoryByNovelId(novelId: Long): List<NovelHistory> =
        database.novel_historyQueries.getHistoryByNovelId(novelId) { chapterId, readAt, readDuration ->
            NovelHistory(chapterId, readAt, readDuration)
        }.awaitAsList()

    override suspend fun getUrlKeyedHistoryByNovelIds(novelIds: List<Long>): Map<Long, List<RestoredHistory>> =
        readInChunks(novelIds) { chunk ->
            database.novel_historyQueries.getUrlKeyedHistoryByNovelIds(chunk) { novelId, url, readAt, readDuration ->
                novelId to RestoredHistory(url, readAt, readDuration)
            }.awaitAsList()
        }.groupBy({ it.first }, { it.second })

    override suspend fun restoreHistory(chapterId: Long, readAt: Instant?, duration: Long) {
        val _ = database.novel_historyQueries.restoreHistory(chapterId, readAt, duration)
    }

    override suspend fun seedLastRead(novelId: Long, readAt: Instant) {
        database.novel_historyQueries.seedLastRead(readAt = readAt, novelId = novelId)
    }

    override suspend fun getTotalReadDuration(): Long =
        database.novel_historyQueries.getTotalReadDuration(MAX_CHAPTER_HISTORY_DURATION_MS).awaitAsOne()
}
