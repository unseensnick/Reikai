package reikai.domain.source

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.ResolvableSource
import eu.kanade.tachiyomi.source.online.UriType
import mihon.domain.manga.model.toDomainManga
import mihon.domain.source.interactor.UpdateMangaFromRemote
import reikai.domain.entry.EntryId
import reikai.util.runCatchingCancellable
import tachiyomi.domain.chapter.interactor.GetChapterByUrlAndMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager

data class ResolvedEntryLink(val entry: EntryId, val chapterId: Long? = null)

/** One link's resolution. The per-source resolver caches live only for this lookup. */
@Inject
class ResolveEntryLink(
    private val sourceManager: SourceManager,
    private val networkToLocalManga: NetworkToLocalManga,
    private val getChapterByUrlAndMangaId: GetChapterByUrlAndMangaId,
    private val updateMangaFromRemote: UpdateMangaFromRemote,
    private val mangaLinks: ResolveMangaLink,
    private val novelLinks: ResolveNovelLink,
) {
    suspend fun await(query: String): ResolvedEntryLink? =
        upstreamHook(query)
            ?: mangaLinks.bySearch(query)?.toTarget()
            ?: novelLinks.byHook(query)?.toTarget()
            ?: mangaLinks.byStoredRow(query)?.toTarget()
            ?: novelLinks.byStoredRow(query)?.toTarget()
            ?: mangaLinks.byGuess(query)?.toTarget()
            ?: novelLinks.byGuess(query)?.toTarget()

    private fun Manga.toTarget() = ResolvedEntryLink(EntryId.Manga(id))

    private fun NovelLinkTarget.toTarget(): ResolvedEntryLink = when (this) {
        is NovelLinkTarget.Novel -> ResolvedEntryLink(EntryId.Novel(novelId))
        is NovelLinkTarget.Chapter -> ResolvedEntryLink(EntryId.Novel(novelId), chapterId)
    }

    private suspend fun upstreamHook(query: String): ResolvedEntryLink? {
        // An extension that throws reading the link is a miss, so the later tiers still run
        return runCatchingCancellable {
            val source = sourceManager.getAll()
                .filterIsInstance<ResolvableSource>()
                .firstOrNull { it.getUriType(query) != UriType.Unknown }

            val manga = source?.getManga(query)?.let {
                networkToLocalManga(it.toDomainManga(source.id))
            }

            val chapter = if (source?.getUriType(query) == UriType.Chapter && manga != null) {
                source.getChapter(query)?.let { getChapterFromSChapter(it, manga, source) }
            } else {
                null
            }

            manga?.let { ResolvedEntryLink(EntryId.Manga(it.id), chapter?.id) }
        }.getOrNull()
    }

    private suspend fun getChapterFromSChapter(sChapter: SChapter, manga: Manga, source: Source): Chapter? {
        val localChapter = getChapterByUrlAndMangaId.await(sChapter.url, manga.id)

        if (localChapter != null) return localChapter
        val _ = updateMangaFromRemote(manga, fetchChapters = true).getOrElse { return null }
        return getChapterByUrlAndMangaId.await(sChapter.url, manga.id)
    }
}
