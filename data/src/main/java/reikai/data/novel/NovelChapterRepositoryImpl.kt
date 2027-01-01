package reikai.data.novel

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import logcat.LogPriority
import reikai.data.ChapterBatches
import reikai.data.chapterNameFold
import reikai.data.entry.storeDetails
import reikai.data.foldCase
import reikai.data.likeContaining
import reikai.data.readInChunks
import reikai.domain.entry.ChapterDetails
import reikai.domain.library.StoredType
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.model.NovelChapter
import tachiyomi.core.common.util.lang.toLong
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.Database
import tachiyomi.data.subscribeToList
import tachiyomi.domain.chapter.model.ChapterSummary

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class NovelChapterRepositoryImpl(
    private val database: Database,
) : NovelChapterRepository {

    private val batches = ChapterBatches(
        database,
        StoredType.NOVELS,
        NovelChapter::novelId,
        NovelChapter::id,
        select = { ids, retained -> database.novel_chaptersQueries.getByNovelIds(ids, retained, ::mapNovelChapter) },
        export = { database.novel_chaptersQueries.getForBackup(it, ::mapNovelChapter) },
    )

    override suspend fun getByNovelId(novelId: Long, applyScanlatorFilter: Boolean): List<NovelChapter> =
        database.novel_chaptersQueries.getByNovelId(novelId, applyScanlatorFilter.toLong(), ::mapNovelChapter)
            .awaitAsList()

    override suspend fun getAvailableScanlators(novelId: Long): Set<String> =
        database.novel_excluded_scanlatorQueries.available(novelId).awaitAsList().toSet()

    override fun getAvailableScanlatorsAsFlow(novelId: Long): Flow<Set<String>> =
        database.novel_excluded_scanlatorQueries.available(novelId).subscribeToList()
            .map { it.toSet() }.distinctUntilChanged()

    override suspend fun getExcludedScanlators(novelId: Long): Set<String> =
        database.novel_excluded_scanlatorQueries.excluded(novelId).awaitAsList().toSet()

    override fun getExcludedScanlatorsAsFlow(novelId: Long): Flow<Set<String>> =
        database.novel_excluded_scanlatorQueries.excluded(novelId).subscribeToList()
            .map { it.toSet() }.distinctUntilChanged()

    override suspend fun getExcludedScanlatorsByNovelIds(novelIds: List<Long>): Map<Long, List<String>> =
        readInChunks(novelIds) { database.novel_excluded_scanlatorQueries.excludedByNovelIds(it).awaitAsList() }
            .groupBy({ it.novel_id }, { it.scanlator })

    override suspend fun getExcludedChapterNumbers(novelIds: List<Long>): List<Double> =
        readInChunks(novelIds) { database.novel_excluded_scanlatorQueries.excludedChapterNumbers(it).awaitAsList() }

    override suspend fun setExcludedScanlators(novelId: Long, excludedScanlators: Set<String>) {
        database.transaction {
            val current = getExcludedScanlators(novelId)
            (current - excludedScanlators).forEach { database.novel_excluded_scanlatorQueries.remove(novelId, it) }
            (excludedScanlators - current).forEach { database.novel_excluded_scanlatorQueries.insert(novelId, it) }
        }
    }

    override suspend fun addExcludedScanlators(novelId: Long, excludedScanlators: Set<String>) {
        database.transaction {
            excludedScanlators.forEach { database.novel_excluded_scanlatorQueries.insert(novelId, it) }
        }
    }

    override suspend fun getByNovelIds(
        novelIds: List<Long>,
        includeUnavailable: Boolean,
    ) = batches.read(novelIds, includeUnavailable)

    override suspend fun getForBackup(novelIds: List<Long>) = batches.backup(novelIds)

    override fun getByNovelIdAsFlow(novelId: Long, applyScanlatorFilter: Boolean): Flow<List<NovelChapter>> =
        database.novel_chaptersQueries.getByNovelId(novelId, applyScanlatorFilter.toLong(), ::mapNovelChapter)
            .subscribeToList().distinctUntilChanged()

    override fun getByNovelIdAndPageAsFlow(
        novelId: Long,
        page: String,
        applyScanlatorFilter: Boolean,
    ): Flow<List<NovelChapter>> =
        database.novel_chaptersQueries.getByNovelIdAndPage(
            novelId,
            page,
            applyScanlatorFilter.toLong(),
            ::mapNovelChapter,
        ).subscribeToList().distinctUntilChanged()

    override suspend fun getChapterSummaryByNovelId(novelId: Long): ChapterSummary =
        database.novel_chaptersQueries.getChapterSummaryByNovelId(novelId) { total, latestChapterNumber ->
            ChapterSummary(chapterCount = total, latestChapterNumber = latestChapterNumber)
        }.awaitAsOne()

    override suspend fun getDistinctPages(novelId: Long): List<String> =
        database.novel_chaptersQueries.getDistinctPages(novelId).awaitAsList()

    override suspend fun getNovelIdsWithChapterNameLike(name: String): Set<Long> =
        database.novel_chaptersQueries.getNovelIdsWithChapterNameLike(
            likeContaining(foldCase(name)),
        ).awaitAsList().toSet()

    override suspend fun getById(id: Long): NovelChapter? =
        database.novel_chaptersQueries.getById(id, ::mapNovelChapter).awaitAsOneOrNull()

    override suspend fun getByUrlAndNovelId(url: String, novelId: Long): NovelChapter? =
        database.novel_chaptersQueries.getByUrlAndNovelId(url, novelId, ::mapNovelChapter).awaitAsOneOrNull()

    override suspend fun insert(chapter: NovelChapter): Long? = try {
        database.transactionWithResult { insertRow(chapter) }
    } catch (e: Exception) {
        logcat(LogPriority.ERROR, e) { "Failed to insert a novel chapter (novelId=${chapter.novelId})" }
        null
    }

    override suspend fun update(chapter: NovelChapter): Boolean = try {
        updateRow(chapter)
        true
    } catch (e: Exception) {
        logcat(LogPriority.ERROR, e) { "Failed to update novel chapter id=${chapter.id}" }
        false
    }

    override suspend fun updateAll(chapters: List<NovelChapter>): Boolean = try {
        database.transaction {
            chapters.forEach { updateRow(it) }
        }
        true
    } catch (e: Exception) {
        logcat(LogPriority.ERROR, e) { "Failed to batch-update ${chapters.size} novel chapters" }
        false
    }

    override suspend fun keepRawNumbers(novelId: Long, numbers: Map<String, Double>) {
        if (numbers.isEmpty()) return
        database.transaction {
            numbers.forEach { (url, number) -> database.novel_chaptersQueries.keepRawNumber(number, novelId, url) }
        }
    }

    override suspend fun updateFromRemote(
        removedIds: List<Long>,
        added: List<NovelChapter>,
        updated: List<NovelChapter>,
    ): List<NovelChapter> = database.transactionWithResult {
        removedIds.forEach { database.novel_chaptersQueries.delete(it) }
        // Read inside the transaction, as the manga sync does, so a sync racing another never adds a
        // chapter the novel already has.
        val existing = readInChunks(added.map { it.novelId }.distinct()) { ids ->
            database.novel_chaptersQueries.listedUrls(ids, ::Pair).awaitAsList()
        }.toMutableSet()
        val stored = added.filter { existing.add(it.novelId to it.url) }.map { it.copy(id = insertRow(it)) }
        updated.forEach { chapter ->
            database.novel_chaptersQueries.update(
                novelId = null, url = null, name = chapter.name, nameFolded = chapterNameFold(chapter.name),
                read = null, bookmark = null,
                lastTextProgress = null, chapterNumber = chapter.chapterNumber, sourceOrder = chapter.sourceOrder,
                dateFetch = null, dateUpload = chapter.dateUpload, page = chapter.page,
                scanlator = chapter.scanlator, scanlators = chapter.scanlators,
                rawChapterNumber = chapter.rawChapterNumber, chapterId = chapter.id,
            )
            storeDetails(chapter.id, chapter)
        }
        stored
    }

    override suspend fun setLastTextProgress(id: Long, progress: Long): Boolean = try {
        database.novel_chaptersQueries.updateUserState(
            read = null,
            bookmark = null,
            lastTextProgress = progress,
            chapterId = id,
        )
        true
    } catch (e: Exception) {
        logcat(LogPriority.ERROR, e) { "Failed to update novel chapter id=$id" }
        false
    }

    override suspend fun setBookmarkBulk(ids: List<Long>, bookmark: Boolean): Boolean = try {
        database.transaction {
            ids.forEach { id ->
                database.novel_chaptersQueries.updateUserState(
                    read = null,
                    bookmark = bookmark,
                    lastTextProgress = null,
                    chapterId = id,
                )
            }
        }
        true
    } catch (e: Exception) {
        logcat(LogPriority.ERROR, e) { "Failed to bulk set bookmark on ${ids.size} novel chapters" }
        false
    }

    override suspend fun setReadBulk(ids: List<Long>, read: Boolean): Boolean = try {
        // One transaction for the whole batch. Marking unread also rewinds text progress.
        database.transaction {
            if (!read) database.release_referenceQueries.ensureWriter()
            ids.forEach { id ->
                if (!read) database.release_referenceQueries.resetNovelProgress(id)
                database.novel_chaptersQueries.updateUserState(
                    read = read,
                    bookmark = null,
                    lastTextProgress = if (!read) 0L else null,
                    chapterId = id,
                )
            }
        }
        true
    } catch (e: Exception) {
        logcat(LogPriority.ERROR, e) { "Failed to bulk set read on ${ids.size} novel chapters" }
        false
    }

    /** Returns the new row's id, which `last_insert_rowid()` only gives back inside the caller's transaction. */
    private suspend fun insertRow(chapter: NovelChapter): Long {
        database.novel_chaptersQueries.insert(
            novelId = chapter.novelId,
            url = chapter.url,
            name = chapter.name,
            nameFolded = chapterNameFold(chapter.name),
            read = chapter.read,
            bookmark = chapter.bookmark,
            lastTextProgress = chapter.lastTextProgress,
            chapterNumber = chapter.chapterNumber,
            sourceOrder = chapter.sourceOrder,
            dateFetch = chapter.dateFetch,
            dateUpload = chapter.dateUpload,
            page = chapter.page,
            scanlator = chapter.scanlator,
            scanlators = chapter.scanlators,
            rawChapterNumber = chapter.rawChapterNumber,
        )
        val id = database.novel_chaptersQueries.selectLastInsertedRowId().awaitAsOne()
        if (chapter.details != ChapterDetails.NONE || chapter.match.language != null) storeDetails(id, chapter)
        return id
    }

    private suspend fun storeDetails(id: Long, chapter: NovelChapter) =
        database.novel_chaptersQueries.storeDetails(id, chapter.details, chapter.match.language)

    private suspend fun updateRow(chapter: NovelChapter) {
        database.novel_chaptersQueries.update(
            novelId = chapter.novelId,
            url = chapter.url,
            name = chapter.name,
            nameFolded = chapterNameFold(chapter.name),
            read = chapter.read,
            bookmark = chapter.bookmark,
            lastTextProgress = chapter.lastTextProgress,
            chapterNumber = chapter.chapterNumber,
            sourceOrder = chapter.sourceOrder,
            dateFetch = chapter.dateFetch,
            dateUpload = chapter.dateUpload,
            page = chapter.page,
            scanlator = chapter.scanlator,
            scanlators = chapter.scanlators,
            rawChapterNumber = chapter.rawChapterNumber,
            chapterId = chapter.id,
        )
    }
}
