package reikai.domain.source

import eu.kanade.tachiyomi.source.ResolvableSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.UriType
import eu.kanade.tachiyomi.source.ResolvableSource.Resource.Manga as LinkedManga
import eu.kanade.tachiyomi.source.online.ResolvableSource as LegacyResolvableSource

/**
 * Whether this source says it can read [url], by API 1.7's interface or the one before it, which a novel extension
 * may still be built on and fails to load without.
 */
fun Source.readsLink(url: String): Boolean = when (this) {
    is ResolvableSource -> isResolvable(url)
    is LegacyResolvableSource -> getUriType(url) != UriType.Unknown
    else -> false
}

/** The series, and the chapter where it names one, [url] opens on this source. */
suspend fun Source.readLink(url: String): LinkedManga? = when (this) {
    is ResolvableSource -> resolve(url) as? LinkedManga
    is LegacyResolvableSource -> getManga(url)?.let {
        LinkedManga(it, if (getUriType(url) == UriType.Chapter) getChapter(url) else null)
    }
    else -> null
}
