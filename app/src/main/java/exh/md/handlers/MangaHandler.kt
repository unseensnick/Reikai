package exh.md.handlers

import exh.md.service.MangaDexService
import exh.md.utils.MdConstants

class MangaHandler(private val service: MangaDexService) {

    // Random-manga id for the Browse "Random" button; the caller opens it via an id: search.
    suspend fun fetchRandomMangaId(): String = service.randomManga().data.id

    // The title id a chapter belongs to, for a shared chapter link.
    suspend fun getMangaFromChapterId(chapterId: String): String? =
        service.viewChapter(chapterId).data.relationships.firstOrNull { it.type == MdConstants.Types.manga }?.id
}
