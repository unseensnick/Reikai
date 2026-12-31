package exh.source

import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import kotlinx.coroutines.currentCoroutineContext
import logcat.LogPriority
import okhttp3.Request
import okhttp3.Response
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.system.logcat
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * A gallery wrapper's update: the extension's own details and chapters, with this source's metadata
 * laid over the details by [parseOver]. Starting from the extension keeps what the metadata does not
 * carry, its description, status and update strategy among them, so a finished gallery the extension
 * fetches once is not refetched by every library update.
 */
suspend fun DelegatedHttpSource.layeredMangaUpdate(
    manga: SManga,
    chapters: List<SChapter>,
    fetchDetails: Boolean,
    fetchChapters: Boolean,
    detailsRequest: suspend (SManga) -> Request = { mangaDetailsRequest(it) },
    parseOver: suspend (base: SManga, response: Response) -> SManga,
): SMangaUpdate {
    val own = delegate.getMangaUpdate(manga, chapters, fetchDetails, fetchChapters)
    // An extension may return details and chapters whatever it was asked for; what it was not asked for
    // would be saved over this source's metadata or the stored chapters.
    val ownChapters = if (fetchChapters) own.chapters() else chapters
    if (!fetchDetails) return SMangaUpdate(manga, ownChapters)
    // A details parse may leave the url and title unset, and the metadata keys its row on the url
    // and copies the title, so both fall back to the stored entry.
    val base = own.manga().also {
        it.url = manga.url
        if (it.title.isBlank()) it.title = manga.title
    }
    return runCatchingCancellable {
        SMangaUpdate(parseOver(base, client.newCall(detailsRequest(manga)).awaitSuccess()), ownChapters)
    }.getOrElse { e ->
        // A gallery add retries on its own, so the failure goes to it rather than saving a gallery without tags
        if (currentCoroutineContext()[KeepMetadataErrors.Key] != null) throw e
        logcat(LogPriority.WARN, e) { "Gallery metadata failed, keeping the extension's details: ${manga.url}" }
        // The stored tags carry their groups, which the extension's flat ones would drop until the next refresh
        if (!manga.genre.isNullOrBlank()) base.genre = manga.genre
        SMangaUpdate(base, ownChapters)
    }
}

/** Set around a gallery add, so a failed metadata fetch reaches its retry instead of the fallback above. */
object KeepMetadataErrors : AbstractCoroutineContextElement(Key) {
    object Key : CoroutineContext.Key<KeepMetadataErrors>
}
