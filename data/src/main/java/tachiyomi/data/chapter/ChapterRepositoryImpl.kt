package tachiyomi.data.chapter

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
import reikai.data.ChapterBatches
import reikai.data.chapter.mapChapterMatch
import reikai.data.chapterNameFold
import reikai.data.entry.mapChapterDetails
import reikai.data.entry.storeDetails
import reikai.data.foldCase
import reikai.data.likeContaining
import reikai.data.readInChunks
import reikai.domain.chapter.chapterGroups
import reikai.domain.entry.ChapterDetails
import reikai.domain.library.StoredType
import tachiyomi.core.common.util.lang.toLong
import tachiyomi.data.Database
import tachiyomi.data.subscribeToList
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterRemoteUpdate
import tachiyomi.domain.chapter.model.ChapterStats
import tachiyomi.domain.chapter.model.ChapterSummary
import tachiyomi.domain.chapter.model.ChapterThumbnail
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.repository.ChapterRepository
import kotlin.time.Instant

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class ChapterRepositoryImpl(
    private val database: Database,
) : ChapterRepository {

    // RK -->
    private val batches = ChapterBatches(
        database,
        StoredType.MANGA,
        Chapter::mangaId,
        Chapter::id,
        select = { ids, retained -> database.chapterQueries.getChaptersByMangaIds(ids, retained, ::mapChapter) },
        export = { database.chapterQueries.getForBackup(it, ::mapChapter) },
    )
    // RK <--

    override suspend fun update(chapterUpdate: ChapterUpdate) {
        partialUpdate(chapterUpdate)
    }

    override suspend fun updateAll(chapterUpdates: List<ChapterUpdate>) {
        partialUpdate(*chapterUpdates.toTypedArray())
    }

    // RK -->
    override suspend fun keepSuppliedNumbers(mangaId: Long, numbers: Map<String, Double>) {
        if (numbers.isEmpty()) return
        database.transaction {
            numbers.forEach { (url, number) -> database.chapterQueries.keepSuppliedNumber(number, mangaId, url) }
        }
    }
    // RK <--

    override suspend fun updateFromRemote(
        removedIds: List<Long>,
        added: List<Chapter>,
        updated: List<ChapterRemoteUpdate>,
    ): List<Chapter> {
        return database.transactionWithResult {
            if (removedIds.isNotEmpty()) {
                database.chapterQueries.removeChaptersWithIds(removedIds)
            }
            // RK: read only addresses while holding the write transaction.
            val existing = readInChunks(added.map { it.mangaId }.distinct()) { ids ->
                database.chapterQueries.listedUrls(ids, ::Pair).awaitAsList()
            }.toMutableSet()
            val stored = added.filter { existing.add(it.mangaId to it.url) }.map { chapter ->
                val chapterId = database.chapterQueries.insertReturningId(
                    mangaId = chapter.mangaId,
                    remoteUrl = chapter.url,
                    remoteName = chapter.name,
                    remoteScanlator = chapter.scanlator.orEmpty(), // RK: keep the original label
                    remoteScanlators = chapterGroups(chapter.scanlators, chapter.scanlator), // RK
                    userRead = chapter.read,
                    userBookmark = chapter.bookmark,
                    userLastPageRead = chapter.lastPageRead,
                    remoteChapterNumber = chapter.chapterNumber,
                    remoteOrder = chapter.sourceOrder,
                    stateDateFetch = chapter.dateFetch,
                    remoteDateUpload = chapter.dateUpload,
                    remoteMemo = chapter.memo,
                    pageCount = chapter.pageCount, // RK: the chapter's page count column
                    nameFolded = chapterNameFold(chapter.name), // RK: the `chapter:` search's fold
                )
                    .awaitAsOne()
                // RK -->
                if (chapter.details != ChapterDetails.NONE || chapter.match.language != null) {
                    database.chapterQueries.storeDetails(chapterId, chapter.details, chapter.match.language)
                }
                // RK <--
                chapter.copy(id = chapterId)
            }
            updated.forEach { chapterUpdate ->
                database.chapterQueries.updateRemote(
                    remoteName = chapterUpdate.name,
                    nameFolded = chapterNameFold(chapterUpdate.name), // RK
                    remoteScanlator = chapterUpdate.scanlator.orEmpty(), // RK
                    remoteScanlators = chapterGroups(chapterUpdate.scanlators, chapterUpdate.scanlator), // RK
                    remoteChapterNumber = chapterUpdate.chapterNumber,
                    remoteOrder = chapterUpdate.sourceOrder,
                    remoteDateUpload = chapterUpdate.dateUpload,
                    id = chapterUpdate.id,
                    remoteMemo = chapterUpdate.memo,
                )
                // RK -->
                chapterUpdate.details?.let {
                    database.chapterQueries.storeDetails(chapterUpdate.id, it, chapterUpdate.language)
                }
                // RK <--
            }
            stored
        }
    }

    private suspend fun partialUpdate(vararg chapterUpdates: ChapterUpdate) {
        database.transaction {
            chapterUpdates.forEach { chapterUpdate ->
                // RK --> an explicit rewind of an unfinished chapter leaves read unchanged
                if (chapterUpdate.read == false && chapterUpdate.lastPageRead == 0) {
                    database.release_referenceQueries.ensureWriter()
                    database.release_referenceQueries.resetMangaProgress(chapterUpdate.id)
                }
                // RK <--
                database.chapterQueries.update(
                    userRead = chapterUpdate.read,
                    userBookmark = chapterUpdate.bookmark,
                    userLastPageRead = chapterUpdate.lastPageRead,
                    stateDateFetch = chapterUpdate.dateFetch,
                    id = chapterUpdate.id,
                    pageCount = chapterUpdate.pageCount, // RK: page count column
                )
            }
        }
    }

    override suspend fun getChapterByMangaId(mangaId: Long, applyScanlatorFilter: Boolean): List<Chapter> {
        return database.chapterQueries
            .getChaptersByMangaId(
                mangaId = mangaId,
                applyScanlatorFilter = applyScanlatorFilter.toLong(),
                mapper = ::mapChapter,
            )
            .awaitAsList()
    }

    // RK -->
    override suspend fun getChaptersByMangaIds(
        mangaIds: List<Long>,
        includeUnavailable: Boolean,
    ) = batches.read(mangaIds, includeUnavailable)

    override suspend fun getForBackup(mangaIds: List<Long>) = batches.backup(mangaIds)
    // RK <--

    override suspend fun getChapterSummaryByMangaId(mangaId: Long): ChapterSummary {
        return database.chapterQueries
            .getChapterSummaryByMangaId(mangaId) { total, latestChapterNumber ->
                ChapterSummary(chapterCount = total, latestChapterNumber = latestChapterNumber)
            }
            .awaitAsOne()
    }

    override suspend fun getScanlatorsByMangaId(mangaId: Long): List<String> {
        return database.chapterQueries
            .getScanlatorsByMangaId(mangaId)
            .awaitAsList()
    }

    // RK -->
    override suspend fun getMangaIdsWithChapterNameLike(name: String): Set<Long> {
        return database.chapterQueries
            .getMangaIdsWithChapterNameLike(likeContaining(foldCase(name)))
            .awaitAsList()
            .toSet()
    }
    // RK <--

    override fun getScanlatorsByMangaIdAsFlow(mangaId: Long): Flow<List<String>> {
        return database.chapterQueries
            .getScanlatorsByMangaId(mangaId)
            .subscribeToList()
    }

    override suspend fun getBookmarkedChaptersByMangaId(mangaId: Long): List<Chapter> {
        return database.chapterQueries
            .getBookmarkedChaptersByMangaId(mangaId, ::mapChapter)
            .awaitAsList()
    }

    override suspend fun getChapterById(id: Long): Chapter? {
        return database.chapterQueries
            .getChapterById(id, ::mapChapter)
            .awaitAsOneOrNull()
    }

    override suspend fun getChapterByMangaIdAsFlow(mangaId: Long, applyScanlatorFilter: Boolean): Flow<List<Chapter>> {
        return database.chapterQueries
            .getChaptersByMangaId(
                mangaId = mangaId,
                applyScanlatorFilter = applyScanlatorFilter.toLong(),
                mapper = ::mapChapter,
            )
            .subscribeToList()
    }

    override suspend fun getChapterByUrlAndMangaId(url: String, mangaId: Long): Chapter? {
        return database.chapterQueries
            .getChapterByUrlAndMangaId(mangaId = mangaId, remoteUrl = url, mapper = ::mapChapter)
            .awaitAsOneOrNull()
    }

    // RK: backs GetChapterByUrl for EHentai gallery-version reconciliation.
    override suspend fun getChapterByUrl(url: String): List<Chapter> {
        return database.chapterQueries
            .getChapterByUrl(url, ::mapChapter)
            .awaitAsList()
    }

    private fun mapChapter(
        id: Long,
        mangaId: Long,
        remoteUrl: String,
        remoteName: String,
        remoteScanlator: String?,
        remoteChapterNumber: Double,
        remoteDateUpload: Instant?,
        remoteOrder: Long,
        remoteMemo: JsonObject,
        userRead: Boolean,
        userBookmark: Boolean,
        userLastPageRead: Int,
        stateDateFetch: Instant,
        pageCount: Int, // RK: page count column
        remoteScanlators: List<String>, // RK
        // RK -->
        // Never defaulted: a query leaving them out would read a chapter without its details and say nothing
        contentAccess: Int,
        unlockAt: Instant?,
        note: String?,
        thumbnail: ChapterThumbnail?,
        stats: ChapterStats,
        hasMusic: Boolean,
        suppliedNumber: Double?,
        exactNumber: String? = null,
        volume: String? = null,
        language: String? = null,
        coverage: String? = null,
        readDecision: String? = null,
        correction: Double? = null,
        // RK <--
    ): Chapter = Chapter(
        id = id,
        mangaId = mangaId,
        read = userRead,
        bookmark = userBookmark,
        lastPageRead = userLastPageRead,
        dateFetch = stateDateFetch,
        sourceOrder = remoteOrder,
        url = remoteUrl,
        name = remoteName,
        dateUpload = remoteDateUpload,
        chapterNumber = remoteChapterNumber,
        scanlator = remoteScanlator?.ifBlank { null }, // RK: keep display and download names unchanged
        scanlators = remoteScanlators, // RK
        memo = remoteMemo,
        pageCount = pageCount, // RK: page count column
        match = mapChapterMatch(exactNumber, volume, language, coverage, readDecision, correction), // RK
        details = mapChapterDetails(contentAccess, unlockAt, note, thumbnail, stats, hasMusic), // RK
        suppliedNumber = suppliedNumber, // RK
    )
}
