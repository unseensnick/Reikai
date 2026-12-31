package reikai.domain.novel

import kotlinx.coroutines.flow.Flow
import reikai.domain.novel.model.LibraryNovel
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelUpdate
import reikai.domain.novel.model.NovelUpdateWithRelations
import reikai.domain.novel.model.NovelWithChapterCount
import kotlin.time.Instant

/**
 * Parallel of [tachiyomi.domain.manga.repository.MangaRepository] holding novels in a separate
 * table: CRUD, the library and recent-update reads, and the category junction write.
 */
interface NovelRepository {
    suspend fun getAll(): List<Novel>
    suspend fun getById(id: Long): Novel?

    /** The stored novels among [ids], in one read rather than one per id. */
    suspend fun getByIds(ids: List<Long>): List<Novel>
    suspend fun getByUrlAndSource(url: String, source: String): Novel?
    suspend fun getFavorites(): List<Novel>

    /** Clears every novel's reader settings; false when the write failed. Called by `ResetEntryViewerFlags`. */
    suspend fun resetViewerFlags(): Boolean

    /** Writes [flag] into the [mask] bits of one novel's viewer flags in one statement, leaving the rest; false
     *  when the write failed. */
    suspend fun setViewerFlags(id: Long, flag: Long, mask: Long): Boolean

    /** Non-favorite novels with read progress (read chapters or a mid-chapter position), for the
     *  read-entries backup option. Twin of
     *  [tachiyomi.domain.manga.repository.MangaRepository.getReadMangaNotInLibrary], pinned by
     *  NonLibraryEntryConformanceTest. */
    suspend fun getReadNovelsNotInLibrary(): List<Novel>

    /**
     * Reactive (source id, non-favorite row count) pairs for the Clear database screen's novel
     * section. Twin of `SourceRepository.getSourcesWithNonLibraryManga`, minus the source-manager
     * mapping (novel source ids are Strings; callers resolve display data themselves), pinned by
     * NonLibraryEntryConformanceTest.
     */
    fun getSourcesWithNonLibraryNovelAsFlow(): Flow<List<Pair<String, Long>>>

    /** Reactive favorited novels of [source], read from the novels table alone. */
    fun getFavoritesBySourceAsFlow(source: String): Flow<List<Novel>>

    /** Reactive (source id, favorited novel count) pairs for the Browse Migrate list. */
    fun getSourcesWithLibraryNovelAsFlow(): Flow<List<Pair<String, Long>>>

    /**
     * Delete non-favorite novels of [sources]; with [keepReadNovels] true, rows with progress (a
     * read chapter or a mid-chapter position) survive. Chapters and other child rows go via FK
     * cascade. Twin of `MangaRepository`'s clear-database delete, pinned by NonLibraryEntryConformanceTest.
     */
    suspend fun deleteNonLibraryNovels(sources: List<String>, keepReadNovels: Boolean)

    /**
     * Favorited novels whose title contains [title] (case-insensitive) or that are tracked to the same
     * remote entry, excluding novel [id], each with its chapter count. Backs the browse "possible
     * duplicates" dialog. Runs DB-side over the favorite partial index (mirrors the manga duplicate
     * check, pinned by DuplicateTitleMatchConformanceTest and DuplicateTrackMatchConformanceTest).
     */
    suspend fun getDuplicateLibraryNovel(id: Long, title: String): List<NovelWithChapterCount>

    /** Reactive library read: favorited novels with chapter/unread/download counts + categories. */
    fun getLibraryNovelAsFlow(): Flow<List<LibraryNovel>>

    /**
     * Reactive recent-updates feed: chapters of favorited novels fetched after the novel was added, newest
     * first, with the recents filters applied in SQL: twin of Mihon's `getRecentUpdatesWithFilters`, pinned by
     * UpdatesFeedFilterConformanceTest and RecentsCategoryFilterConformanceTest. [after] is a lower bound on the
     * fetch date, and the feed is bounded in whole days rather than by a row count, as the manga feed is.
     * Downloaded stays a Kotlin filter on both content types, since download state lives on disk.
     * [seriesMerging] is the library's merging switch: on, a merged series with any hidden member is left out.
     */
    fun getFilteredNovelUpdatesAsFlow(
        after: Instant,
        unread: Boolean?,
        started: Boolean?,
        bookmarked: Boolean?,
        includedCategories: List<Long>,
        excludedCategories: List<Long>,
        seriesMerging: Boolean,
        hideExcludedScanlators: Boolean = false,
    ): Flow<List<NovelUpdateWithRelations>>

    /** The library by source and url, for the browse, search and feed lists; silent on a write outside it. */
    fun getFavoritedKeysAsFlow(): Flow<FavoritedNovels>

    /** The stored novel, emitted again only when its row changes, not on another novel's write. */
    fun getByUrlAndSourceAsFlow(url: String, source: String): Flow<Novel?>

    /** The stored novel by its id, which outlives a change of address, emitted again when its row changes. */
    fun getByIdAsFlow(id: Long): Flow<Novel?>

    /** The new row's id, or null when the source already lists this novel or the write failed. */
    suspend fun insert(novel: Novel): Long?

    /**
     * Get-or-insert by (url, source): return the stored row if one exists, else insert [novel] and
     * return it. The single funnel that prevents duplicate library rows. A listing placeholder cover is
     * never stored, and a real one repairs a stored row without one; twin of `NetworkToLocalManga`,
     * pinned by ListedCoverConformanceTest. Callers must route through this with a fresh call rather
     * than deciding insert-vs-update from a cached value.
     */
    suspend fun insertOrGet(novel: Novel): Novel?

    /** Full-row update, for restore, which sets columns back to null; leaves [Novel.nextUpdate] and [Novel.fetchInterval]. */
    suspend fun update(novel: Novel): Boolean

    /** Surgical partial update: writes only the fields [update] sets, the novel twin of
     *  `MangaRepository.update(MangaUpdate)`, pinned by FavoriteAtWriteConformanceTest. Use over
     *  [update] for single-field edits. */
    suspend fun update(update: NovelUpdate): Boolean

    /** All of [updates] in ONE transaction (all or nothing), the novel twin of
     *  `MangaRepository.updateAll`, pinned by BatchUpdateAtomicityConformanceTest. The migration
     *  favorite swap depends on the atomicity: two separate updates could unfavorite the source
     *  after favoriting the target failed. */
    suspend fun updateAll(updates: List<NovelUpdate>): Boolean
    suspend fun setCategories(novelId: Long, categoryIds: List<Long>)

    /** The page count the novel's source sent that a probe of the next page disproved, null when none has. */
    suspend fun getDisprovedPageCount(novelId: Long): Long?

    suspend fun setDisprovedPageCount(novelId: Long, reportedPages: Long)

    /** Forget the disproved count once the source sends another, so a later real shrink to it is probed again. */
    suspend fun clearDisprovedPageCountUnless(novelId: Long, reportedPages: Long)
}
