package exh.md.handlers

import eu.kanade.tachiyomi.source.model.SManga
import exh.md.service.MangaDexService
import exh.md.utils.MdConstants
import reikai.util.runCatchingCancellable
import kotlin.math.roundToInt

class MangaHandler(private val service: MangaDexService) {

    // Random-manga id for the Browse "Random" button; the caller opens it via an id: search.
    suspend fun fetchRandomMangaId(): String = service.randomManga().data.id

    // The title id a chapter belongs to, for a shared chapter link.
    suspend fun getMangaFromChapterId(chapterId: String): String? =
        service.viewChapter(chapterId).data.relationships.firstOrNull { it.type == MdConstants.Types.manga }?.id

    /** A title's rating, null when it has none or the site does not answer, since the details stand without it. */
    suspend fun ratingOf(id: String): SManga.Rating? = runCatchingCancellable { service.mangasRating(id) }
        .getOrNull()?.statistics?.get(id)?.rating?.bayesian?.let { SManga.Rating((it * 10).roundToInt()) }
}
