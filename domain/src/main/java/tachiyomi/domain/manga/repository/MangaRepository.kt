package tachiyomi.domain.manga.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaRemoteUpdate
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.model.MangaWithChapterCount

interface MangaRepository {

    suspend fun getMangaById(id: Long): Manga

    fun getMangaByIdAsFlow(id: Long): Flow<Manga>

    suspend fun getMangaByUrlAndSourceId(url: String, sourceId: Long): Manga?

    fun getMangaByUrlAndSourceIdAsFlow(url: String, sourceId: Long): Flow<Manga?>

    suspend fun getFavorites(): List<Manga>

    // RK: the stored manga among [ids], in one read rather than one per id.
    suspend fun getMangaByIds(ids: List<Long>): List<Manga>

    // RK: favorited adult-source galleries with captured metadata (EHentai update checker).
    suspend fun getExhFavoriteMangaWithMetadata(sources: List<Long>): List<Manga>

    suspend fun getReadMangaNotInLibrary(): List<Manga>

    suspend fun getLibraryManga(): List<LibraryManga>

    fun getLibraryMangaAsFlow(): Flow<List<LibraryManga>>

    fun getFavoritesBySourceId(sourceId: Long): Flow<List<Manga>>

    suspend fun getDuplicateLibraryManga(id: Long, title: String): List<MangaWithChapterCount>

    suspend fun getUpcomingManga(
        statuses: Set<Long>,
        excludedCategories: List<Long>,
        includedCategories: List<Long>,
    ): Flow<List<Manga>>

    suspend fun resetViewerFlags(): Boolean

    // RK: writes [flag] into the [mask] bits of one manga's viewer flags in one statement; false when it failed
    suspend fun setViewerFlags(id: Long, flag: Long, mask: Long): Boolean

    suspend fun deleteNonLibraryManga(sourceIds: List<Long>, keepReadManga: Boolean)

    suspend fun setMangaCategories(mangaId: Long, categoryIds: List<Long>)

    suspend fun getExcludedScanlators(mangaId: Long): Set<String>

    suspend fun getExcludedScanlatorsByMangaIds(mangaIds: List<Long>): Map<Long, List<String>>

    fun getExcludedScanlatorsAsFlow(mangaId: Long): Flow<Set<String>>

    suspend fun setExcludedScanlators(mangaId: Long, excludedScanlators: Set<String>)

    suspend fun update(update: MangaUpdate): Boolean

    suspend fun updateRemote(update: MangaRemoteUpdate): Boolean

    suspend fun updateRemoteMemo(id: Long, memo: JsonObject) // RK

    // RK: the source cover alone; false when the write failed.
    suspend fun updateRemoteCover(id: Long, cover: String): Boolean

    suspend fun updateAll(mangaUpdates: List<MangaUpdate>): Boolean

    suspend fun insertNetworkManga(manga: List<Manga>): List<Manga>
}
