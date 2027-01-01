package tachiyomi.data.history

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
import reikai.domain.backup.MAX_CHAPTER_HISTORY_DURATION_MS
import reikai.domain.readinglog.ReadingActivity
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.Database
import tachiyomi.data.subscribeToList
import tachiyomi.domain.history.model.History
import tachiyomi.domain.history.model.HistoryUpdate
import tachiyomi.domain.history.model.HistoryWithRelations
import tachiyomi.domain.history.repository.HistoryRepository

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class HistoryRepositoryImpl(
    private val database: Database,
    override val activity: ReadingActivity = ReadingActivity(), // RK
) : HistoryRepository {

    // RK: the two category id lists are Reikai's, from the recents filter; empty means no constraint.
    override fun getHistory(
        query: String,
        includedCategories: List<Long>,
        excludedCategories: List<Long>,
    ): Flow<List<HistoryWithRelations>> {
        return database.historyViewQueries
            .history(
                query = query,
                includedEmpty = includedCategories.isEmpty(),
                includedCategories = includedCategories,
                excludedEmpty = excludedCategories.isEmpty(),
                excludedCategories = excludedCategories,
                mapper = HistoryMapper::mapHistoryWithRelations,
            )
            .subscribeToList()
    }

    override suspend fun getLastHistory(): HistoryWithRelations? {
        return database.historyViewQueries
            .getLatestHistory(HistoryMapper::mapHistoryWithRelations)
            .awaitAsOneOrNull()
    }

    override suspend fun getTotalReadDuration(): Long {
        return database.historyQueries
            // RK -->
            .getReadDuration(MAX_CHAPTER_HISTORY_DURATION_MS)
            // RK <--
            .awaitAsOne()
    }

    override suspend fun getHistoryByMangaId(mangaId: Long): List<History> {
        return database.historyQueries
            .getHistoryByMangaId(mangaId, HistoryMapper::mapHistory)
            .awaitAsList()
    }

    override suspend fun resetHistory(historyId: Long) {
        try {
            database.historyQueries.resetHistoryById(historyId)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
        }
    }

    // RK -->
    override suspend fun moveHistory(updates: List<HistoryUpdate>, from: List<Long>) {
        database.transaction {
            database.historyQueries.resetHistoryByIds(from)
            updates.forEach {
                database.historyQueries.upsert(
                    chapterId = it.chapterId,
                    readAt = it.readAt,
                    readDuration = it.sessionReadDuration,
                )
            }
        }
    }
    // RK <--

    override suspend fun resetHistoryByMangaId(mangaId: Long) {
        try {
            // RK --> with what is kept for missing local chapters, or their files would bring it back
            database.transaction {
                database.historyQueries.resetHistoryByMangaId(mangaId)
                database.chapter_tombstoneQueries.resetMangaHistory(mangaId)
            }
            // RK <--
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
        }
    }

    override suspend fun deleteAllHistory(): Boolean {
        return try {
            // RK -->
            activity.clear {
                database.transaction {
                    database.historyQueries.removeAllHistory()
                    database.reading_sessionQueries.removeAllManga()
                    database.chapter_tombstoneQueries.clearMangaHistory().await()
                }
            }
            // RK <--
            true
        } catch (e: Exception) {
            if (e is CancellationException) throw e // RK
            logcat(LogPriority.ERROR, throwable = e)
            false
        }
    }

    override suspend fun deleteResetHistory() {
        database.reading_sessionQueries.removeMangaOfResetHistory() // RK: first, while the rows still say which
        database.historyQueries.removeResettedHistory()
    }

    override suspend fun upsertHistory(historyUpdate: HistoryUpdate) {
        try {
            database.historyQueries.upsert(
                chapterId = historyUpdate.chapterId,
                readAt = historyUpdate.readAt,
                readDuration = historyUpdate.sessionReadDuration,
            )
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
        }
    }

    // RK -->
    override suspend fun upsertAllHistory(historyUpdates: List<HistoryUpdate>) {
        database.transaction {
            historyUpdates.forEach {
                database.historyQueries.upsert(
                    chapterId = it.chapterId,
                    readAt = it.readAt,
                    readDuration = it.sessionReadDuration,
                )
            }
        }
    }
    // RK <--
}
