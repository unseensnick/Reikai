package tachiyomi.domain.chapter.repository

import kotlinx.coroutines.flow.Flow
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterRemoteUpdate
import tachiyomi.domain.chapter.model.ChapterSummary
import tachiyomi.domain.chapter.model.ChapterUpdate

interface ChapterRepository {

    suspend fun update(chapterUpdate: ChapterUpdate)

    suspend fun updateAll(chapterUpdates: List<ChapterUpdate>)

    suspend fun updateFromRemote(
        removedIds: List<Long>,
        added: List<Chapter>,
        updated: List<ChapterRemoteUpdate>,
    ): List<Chapter>

    /** RK: Stores the source's own [numbers] by address. Learning one is no change to the chapter or its series. */
    suspend fun keepSuppliedNumbers(mangaId: Long, numbers: Map<String, Double>)

    suspend fun getChapterByMangaId(mangaId: Long, applyScanlatorFilter: Boolean = false): List<Chapter>

    // RK: Migration includes unavailable originals while ordinary lists only show live releases.
    suspend fun getChaptersByMangaIds(
        mangaIds: List<Long>,
        includeUnavailable: Boolean = false,
    ): Map<Long, List<Chapter>>

    /** RK: Also includes unavailable chapters. The backup reads matching evidence separately. */
    suspend fun getForBackup(mangaIds: List<Long>): Map<Long, List<Chapter>>

    suspend fun getChapterSummaryByMangaId(mangaId: Long): ChapterSummary

    suspend fun getScanlatorsByMangaId(mangaId: Long): List<String>

    // RK: manga owning a chapter whose name contains [name], for the library's `chapter:` search term.
    // Resolved once per query, not per row.
    suspend fun getMangaIdsWithChapterNameLike(name: String): Set<Long>

    fun getScanlatorsByMangaIdAsFlow(mangaId: Long): Flow<List<String>>

    suspend fun getBookmarkedChaptersByMangaId(mangaId: Long): List<Chapter>

    suspend fun getChapterById(id: Long): Chapter?

    suspend fun getChapterByMangaIdAsFlow(mangaId: Long, applyScanlatorFilter: Boolean = false): Flow<List<Chapter>>

    suspend fun getChapterByUrlAndMangaId(url: String, mangaId: Long): Chapter?

    // RK: every chapter across all manga sharing a url, for EHentai gallery-version reconciliation.
    suspend fun getChapterByUrl(url: String): List<Chapter>
}
