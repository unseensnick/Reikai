package reikai.domain.entry

import reikai.domain.library.updateerror.LibraryUpdateError
import reikai.domain.novel.model.CustomNovelInfo
import reikai.domain.novel.model.NovelHistoryWithRelations
import reikai.domain.novel.model.NovelUpdateWithRelations
import reikai.domain.novel.updateerror.NovelUpdateError
import reikai.domain.recents.RecentlyAddedManga
import reikai.domain.recents.RecentlyAddedNovel
import tachiyomi.domain.history.model.HistoryWithRelations
import tachiyomi.domain.manga.model.CustomMangaInfo
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.updates.model.UpdatesWithRelations

/**
 * A user's display-only overrides for one entry of either content type. A null field means "no
 * override, use the source value"; the source row itself is never changed.
 */
interface EntryCustomInfo {
    val title: String?
    val author: String?
    val artist: String?
    val description: String?
    val genre: List<String>?
    val status: Long?
    val thumbnailUrl: String?

    /** Other names the series goes by, searched and shown under the title; empty when none. */
    val altTitles: List<String>

    /** No overrides set: saving this clears the row (Reset to source). */
    val isEmpty: Boolean
        get() = title == null && author == null && artist == null && description == null &&
            genre == null && status == null && thumbnailUrl == null && altTitles.isEmpty()
}

/**
 * Writes these overrides through [write], or clears the row through [clear] when nothing is set (Reset to
 * source), so a cleared edit leaves no empty row. Both content types' SetCustom*Info save through here.
 */
suspend fun EntryCustomInfo.saveOrClear(write: suspend () -> Unit, clear: suspend () -> Unit) {
    if (isEmpty) clear() else write()
}

/**
 * The overrides a restore writes over [device]'s row: each field the device set stays, and [backup] fills
 * only the ones it left unset, so a restore never undoes an edit made on the device.
 */
fun restoredCustomInfo(backup: EntryCustomInfo, device: EntryCustomInfo?): EntryCustomInfo =
    if (device == null) {
        backup
    } else {
        RestoredCustomInfo(
            title = device.title ?: backup.title,
            author = device.author ?: backup.author,
            artist = device.artist ?: backup.artist,
            description = device.description ?: backup.description,
            genre = device.genre ?: backup.genre,
            status = device.status ?: backup.status,
            thumbnailUrl = device.thumbnailUrl ?: backup.thumbnailUrl,
            altTitles = device.altTitles.ifEmpty { backup.altTitles },
        )
    }

private data class RestoredCustomInfo(
    override val title: String?,
    override val author: String?,
    override val artist: String?,
    override val description: String?,
    override val genre: List<String>?,
    override val status: Long?,
    override val thumbnailUrl: String?,
    override val altTitles: List<String>,
) : EntryCustomInfo

/** These overrides as [mangaId]'s stored row. */
fun EntryCustomInfo.toCustomMangaInfo(mangaId: Long) =
    CustomMangaInfo(mangaId, title, author, artist, description, genre, status, thumbnailUrl, altTitles)

/** These overrides as [novelId]'s stored row. */
fun EntryCustomInfo.toCustomNovelInfo(novelId: Long) =
    CustomNovelInfo(novelId, title, author, artist, description, genre, status, thumbnailUrl, altTitles)

/**
 * Each set field wins, the rest pass through. Novels reach this too, since the library renders a novel
 * as a manga-shaped row; the overlay is applied at the display read so filter, sort, search and grouping
 * keep reading the source values.
 */
fun Manga.withCustomInfo(custom: EntryCustomInfo?): Manga {
    if (custom == null) return this
    return copy(
        title = custom.title ?: title,
        author = custom.author ?: author,
        artist = custom.artist ?: artist,
        description = custom.description ?: description,
        genre = custom.genre ?: genre,
        status = custom.status ?: status,
        thumbnailUrl = custom.thumbnailUrl ?: thumbnailUrl,
    )
}

/**
 * Lays each row's override over it, keyed by the entry's real id. Every feed runs this after its filters
 * and download lookups, which read the stored title a download folder is named from.
 */
inline fun <T> List<T>.overlayCustomInfo(
    byId: Map<Long, EntryCustomInfo>,
    id: (T) -> Long,
    apply: T.(EntryCustomInfo?) -> T,
): List<T> = if (byId.isEmpty()) this else map { it.apply(byId[id(it)]) }

// The feed rows draw only a title and a cover, so those are the only fields they take.

fun UpdatesWithRelations.withCustomInfo(custom: EntryCustomInfo?): UpdatesWithRelations {
    if (custom == null) return this
    return copy(
        mangaTitle = custom.title ?: mangaTitle,
        coverData = coverData.copy(url = custom.thumbnailUrl ?: coverData.url),
    )
}

fun NovelUpdateWithRelations.withCustomInfo(custom: EntryCustomInfo?): NovelUpdateWithRelations {
    if (custom == null) return this
    return copy(
        novelTitle = custom.title ?: novelTitle,
        coverData = coverData.copy(url = custom.thumbnailUrl ?: coverData.url),
    )
}

fun HistoryWithRelations.withCustomInfo(custom: EntryCustomInfo?): HistoryWithRelations {
    if (custom == null) return this
    return copy(
        title = custom.title ?: title,
        coverData = coverData.copy(url = custom.thumbnailUrl ?: coverData.url),
    )
}

fun NovelHistoryWithRelations.withCustomInfo(custom: EntryCustomInfo?): NovelHistoryWithRelations {
    if (custom == null) return this
    return copy(
        title = custom.title ?: title,
        coverData = coverData.copy(url = custom.thumbnailUrl ?: coverData.url),
    )
}

fun RecentlyAddedManga.withCustomInfo(custom: EntryCustomInfo?): RecentlyAddedManga {
    if (custom == null) return this
    return copy(
        title = custom.title ?: title,
        coverData = coverData.copy(url = custom.thumbnailUrl ?: coverData.url),
    )
}

fun LibraryUpdateError.withCustomInfo(custom: EntryCustomInfo?): LibraryUpdateError {
    if (custom == null) return this
    return copy(mangaTitle = custom.title ?: mangaTitle, thumbnailUrl = custom.thumbnailUrl ?: thumbnailUrl)
}

fun NovelUpdateError.withCustomInfo(custom: EntryCustomInfo?): NovelUpdateError {
    if (custom == null) return this
    return copy(novelTitle = custom.title ?: novelTitle, thumbnailUrl = custom.thumbnailUrl ?: thumbnailUrl)
}

fun RecentlyAddedNovel.withCustomInfo(custom: EntryCustomInfo?): RecentlyAddedNovel {
    if (custom == null) return this
    return copy(
        title = custom.title ?: title,
        coverData = coverData.copy(url = custom.thumbnailUrl ?: coverData.url),
    )
}
