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
import reikai.data.entry.setDetails
import reikai.data.readInChunks
import reikai.data.updates.NO_ROW_LIMIT
import reikai.data.updates.subscribeToWholeDays
import reikai.domain.entry.SourceDetails
import reikai.domain.novel.FavoritedNovels
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.LibraryNovel
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelUpdate
import reikai.domain.novel.model.NovelUpdateWithRelations
import reikai.domain.novel.model.NovelWithChapterCount
import reikai.domain.source.healedCover
import reikai.domain.source.keptCover
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.Database
import tachiyomi.data.subscribeToList
import tachiyomi.data.subscribeToOneOrNull
import kotlin.time.Instant

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class NovelRepositoryImpl(
    private val database: Database,
) : NovelRepository {

    override suspend fun getAll(): List<Novel> =
        database.novelsQueries.findAll(::mapNovel).awaitAsList()

    override suspend fun getById(id: Long): Novel? =
        database.novelsQueries.findById(id, ::mapNovel).awaitAsOneOrNull()

    override suspend fun getByIds(ids: List<Long>): List<Novel> =
        readInChunks(ids) { database.novelsQueries.findByIds(it, ::mapNovel).awaitAsList() }

    override suspend fun getByUrlAndSource(url: String, source: String): Novel? =
        database.novelsQueries.findByUrlAndSource(url, source, ::mapNovel).awaitAsOneOrNull()

    override suspend fun getFavorites(): List<Novel> =
        database.novelsQueries.findFavorites(::mapNovel).awaitAsList()

    override suspend fun resetViewerFlags(): Boolean =
        try {
            database.novelsQueries.resetViewerFlags()
            true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            false
        }

    override suspend fun setViewerFlags(id: Long, flag: Long, mask: Long): Boolean =
        try {
            database.novelsQueries.setViewerFlagBits(mask = mask, flag = flag, id = id)
            true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to set viewer flags of novel id=$id" }
            false
        }

    override suspend fun getReadNovelsNotInLibrary(): List<Novel> =
        database.novelsQueries.getReadNovelsNotInLibrary(::mapNovel).awaitAsList()

    override fun getSourcesWithNonLibraryNovelAsFlow(): Flow<List<Pair<String, Long>>> =
        database.novelsQueries.getSourcesWithNonLibraryNovel { source, count -> source to count }
            .subscribeToList()

    override fun getFavoritesBySourceAsFlow(source: String): Flow<List<Novel>> =
        database.novelsQueries.findFavoritesBySource(source, ::mapNovel).subscribeToList()

    override fun getSourcesWithLibraryNovelAsFlow(): Flow<List<Pair<String, Long>>> =
        database.novelsQueries.getSourcesWithLibraryNovel { source, count -> source to count }
            .subscribeToList()

    override suspend fun deleteNonLibraryNovels(sources: List<String>, keepReadNovels: Boolean) {
        database.novelsQueries.deleteNonLibraryNovel(sources, if (keepReadNovels) 1L else 0L)
    }

    override suspend fun getDuplicateLibraryNovel(id: Long, title: String): List<NovelWithChapterCount> =
        database.novelsQueries.getDuplicateLibraryNovel(id, title, ::mapNovelWithChapterCount).awaitAsList()

    override fun getLibraryNovelAsFlow(): Flow<List<LibraryNovel>> =
        database.novelLibraryViewQueries.novelLibrary(::mapLibraryNovel).subscribeToList()

    override fun getFilteredNovelUpdatesAsFlow(
        after: Instant,
        unread: Boolean?,
        started: Boolean?,
        bookmarked: Boolean?,
        includedCategories: List<Long>,
        excludedCategories: List<Long>,
        seriesMerging: Boolean,
        hideExcludedScanlators: Boolean,
    ): Flow<List<NovelUpdateWithRelations>> =
        database.novelUpdatesViewQueries.getRecentNovelUpdatesWithFilters(
            after = after,
            read = unread?.let { !it },
            started = started?.let { if (it) 1L else 0L },
            bookmarked = bookmarked,
            hideExcludedScanlators = if (hideExcludedScanlators) 1L else 0L,
            seriesMerging = if (seriesMerging) 1L else 0L,
            includedEmpty = includedCategories.isEmpty(),
            includedCategories = includedCategories,
            excludedEmpty = excludedCategories.isEmpty(),
            excludedCategories = excludedCategories,
            limit = NO_ROW_LIMIT,
            mapper = ::mapNovelUpdate,
        ).subscribeToWholeDays(NovelUpdateWithRelations::novelId, NovelUpdateWithRelations::dateFetch)

    // Every novels-table write re-runs the query, browsed rows included; distinct keeps those from reaching a list.
    override fun getFavoritedKeysAsFlow(): Flow<FavoritedNovels> =
        database.novelsQueries.findFavorites(::mapNovel).subscribeToList()
            .map(FavoritedNovels::of)
            .distinctUntilChanged()

    override fun getByUrlAndSourceAsFlow(url: String, source: String): Flow<Novel?> =
        database.novelsQueries.findByUrlAndSource(url, source, ::mapNovel).subscribeToOneOrNull()
            .distinctUntilChanged()

    override fun getByIdAsFlow(id: Long): Flow<Novel?> =
        database.novelsQueries.findById(id, ::mapNovel).subscribeToOneOrNull().distinctUntilChanged()

    override suspend fun insertOrGet(novel: Novel): Novel? {
        val listed = novel.copy(thumbnailUrl = keptCover(null, novel.thumbnailUrl))
        val stored = getByUrlAndSource(listed.url, listed.source) ?: run {
            // A writer that stored the same novel since the read above wins, and this insert stores nothing
            val _ = insert(listed)
            getByUrlAndSource(listed.url, listed.source)
        } ?: return null
        val cover = healedCover(stored.thumbnailUrl, listed.thumbnailUrl) ?: return stored
        val healed = update(NovelUpdate(stored.id) { thumbnailUrl = cover })
        return if (healed) stored.copy(thumbnailUrl = cover) else stored
    }

    // A RETURNING insert announces itself before the device driver runs it; a transaction holds that
    // notice until the commit, so watchers re-read a row that exists
    override suspend fun insert(novel: Novel): Long? = try {
        database.transactionWithResult {
            database.novelsQueries.insert(
                source = novel.source,
                url = novel.url,
                title = novel.title,
                author = novel.author,
                artist = novel.artist,
                description = novel.description,
                genre = novel.genre,
                status = novel.status,
                thumbnailUrl = novel.thumbnailUrl,
                favoriteAt = novel.favoriteAt,
                lastUpdate = novel.lastUpdate,
                initialized = novel.initialized,
                chapterFlags = novel.chapterFlags,
                updateStrategy = novel.updateStrategy,
                coverLastModified = novel.coverLastModified,
                totalPages = novel.totalPages,
                notes = novel.notes,
                viewerFlags = novel.viewerFlags,
            ).awaitAsOneOrNull()?.also { id ->
                if (novel.details != SourceDetails.NONE) database.novelsQueries.setDetails(id, novel.details)
            }
        }
    } catch (e: Exception) {
        logcat(LogPriority.ERROR, e) { "Failed to insert novel '${novel.url}' (source=${novel.source})" }
        null
    }

    override suspend fun update(novel: Novel): Boolean = try {
        database.transaction {
            database.novelsQueries.update(
                source = novel.source,
                url = novel.url,
                title = novel.title,
                author = novel.author,
                artist = novel.artist,
                description = novel.description,
                genre = novel.genre,
                status = novel.status,
                thumbnailUrl = novel.thumbnailUrl,
                favoriteAt = novel.favoriteAt,
                lastUpdate = novel.lastUpdate,
                initialized = novel.initialized,
                chapterFlags = novel.chapterFlags,
                updateStrategy = novel.updateStrategy,
                coverLastModified = novel.coverLastModified,
                totalPages = novel.totalPages,
                notes = novel.notes,
                viewerFlags = novel.viewerFlags,
                novelId = novel.id,
            )
            database.novelsQueries.setDetails(novel.id, novel.details)
        }
        true
    } catch (e: Exception) {
        logcat(LogPriority.ERROR, e) { "Failed to update novel id=${novel.id}" }
        false
    }

    override suspend fun update(update: NovelUpdate): Boolean = try {
        database.transaction { write(update) }
        true
    } catch (e: Exception) {
        logcat(LogPriority.ERROR, e) { "Failed to partial-update novel id=${update.id}" }
        false
    }

    override suspend fun updateAll(updates: List<NovelUpdate>): Boolean = try {
        database.transaction { updates.forEach { write(it) } }
        true
    } catch (e: Exception) {
        logcat(LogPriority.ERROR, e) { "Failed to batch-update ${updates.size} novels" }
        false
    }

    override suspend fun setCategories(novelId: Long, categoryIds: List<Long>) {
        database.transaction {
            database.novels_categoriesQueries.delete(novelId)
            categoryIds.forEach { categoryId ->
                database.novels_categoriesQueries.insert(novelId, categoryId)
            }
        }
    }

    override suspend fun getDisprovedPageCount(novelId: Long): Long? =
        database.novel_disproved_page_countQueries.getReportedPages(novelId).awaitAsOneOrNull()

    override suspend fun setDisprovedPageCount(novelId: Long, reportedPages: Long) {
        database.novel_disproved_page_countQueries.setReportedPages(novelId, reportedPages)
    }

    override suspend fun clearDisprovedPageCountUnless(novelId: Long, reportedPages: Long) {
        database.novel_disproved_page_countQueries.clearUnlessReported(novelId, reportedPages)
    }

    private suspend fun write(update: NovelUpdate) = with(update) {
        database.novelsQueries.partialUpdate(
            title = title,
            authorSet = isSet(::author),
            author = author,
            artistSet = isSet(::artist),
            artist = artist,
            descriptionSet = isSet(::description),
            description = description,
            status = status,
            thumbnailUrlSet = isSet(::thumbnailUrl),
            thumbnailUrl = thumbnailUrl,
            favoriteAtSet = isSet(::favoriteAt),
            favoriteAt = favoriteAt,
            lastUpdate = lastUpdate,
            initialized = initialized,
            chapterFlags = chapterFlags,
            coverLastModified = coverLastModified,
            totalPages = totalPages,
            notes = notes,
            viewerFlags = viewerFlags,
            nextUpdate = nextUpdate,
            calculateInterval = fetchInterval?.toLong(),
            id = id,
        )
        if (isSet(::genre)) database.novelsQueries.setGenre(genre = genre, id = id)
        details?.let { database.novelsQueries.setDetails(id, it) }
    }
}
