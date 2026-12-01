package reikai.domain.source

import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource

/** [manga]'s page as its extension addresses it, or null when that rule throws, as one may on a path it
 *  did not produce. */
internal fun HttpSource.mangaUrlOrNull(manga: SManga): String? = runCatching { getMangaUrl(manga) }.getOrNull()

/** The page at [path] alone. The title is blank rather than unset, since a rule may read it (MangaDex's slug). */
internal fun HttpSource.mangaUrlAt(path: String): String? = mangaUrlOrNull(
    SManga.create().apply {
        url = path
        title = ""
    },
)
