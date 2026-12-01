package reikai.domain.source

import dev.zacsweers.metro.Inject
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import mihon.domain.manga.model.toDomainManga
import reikai.util.runCatchingCancellable
import tachiyomi.domain.manga.interactor.GetMangaByUrlAndSourceId
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager

/**
 * Reads a shared link as a manga series for an extension without the link hooks: its search, then a stored
 * row, then a checked guess from the address, over the same [SharedLink] rules [ResolveNovelLink] uses.
 */
class ResolveMangaLink(
    private val onlineSources: suspend () -> List<HttpSource>,
    private val storedManga: suspend (url: String, sourceId: Long) -> Manga?,
    private val networkToLocalManga: suspend (Manga) -> Manga,
    private val isEnabled: (HttpSource) -> Boolean,
) {

    @Inject
    constructor(
        sourceManager: SourceManager,
        getMangaByUrlAndSourceId: GetMangaByUrlAndSourceId,
        networkToLocalManga: NetworkToLocalManga,
        sourcePreferences: SourcePreferences,
    ) : this(
        { sourceManager.getOnlineSources() },
        { url, sourceId -> getMangaByUrlAndSourceId.await(url, sourceId) },
        { networkToLocalManga(it) },
        // The global search's rule (SearchViewModel.searchableSources), which a tie falls through to.
        { source ->
            source.lang in sourcePreferences.enabledLanguages.get() &&
                "${source.id}" !in sourcePreferences.disabledSources.get()
        },
    )

    /**
     * The series in the link's site's own search for it, as the keiyoushi UrlActivity asks for it. Two enabled
     * sources finding it (one extension's languages) is a tie the app does not break: the user picks in the global
     * search the link then falls through to.
     */
    suspend fun bySearch(text: String): Manga? {
        val link = SharedLink.parse(text) ?: return null
        var found: Pair<HttpSource, SManga>? = null
        for (source in onlineSources().filter { isEnabled(it) && link.relativeTo(it.baseUrl) != null }) {
            val results = runCatchingCancellable {
                source.getSearchManga(1, text.trim(), source.getFilterList()).mangas
            }.getOrNull() ?: continue
            val result =
                link.soleResult(results) { listOfNotNull(source.mangaUrlOrNull(it), source.mangaUrlAt(it.url)) }
                    ?: continue
            if (found != null) return null
            found = source to result
        }
        return found?.let { (source, result) -> networkToLocalManga(result.toDomainManga(source.id)) }
    }

    suspend fun byStoredRow(text: String): Manga? = single(text)?.stored

    suspend fun byGuess(text: String): Manga? {
        // A stored match names nothing, so it is never guessed again.
        val match = single(text) ?: return null
        val first = match.named.firstOrNull() ?: return null
        val (series, chapterPaths) = series(match.source, first) ?: return null
        val path = SharedLink.spelling(match.named, chapterPaths) ?: return null
        if (SharedLink.isBelowTheSameEntry(path, series.title) { series(match.source, it)?.first?.title }) return null
        return networkToLocalManga(series.copy(url = path))
    }

    private val matches = HashMap<String, SharedLink.Match<HttpSource, Manga>?>()

    // Kept per text, since a stored-row miss is followed by a guess over the same match.
    private suspend fun single(text: String) = if (text in matches) {
        matches[text]
    } else {
        SharedLink.parse(text)?.matchOne(
            onlineSources(),
            siteOf = { it.baseUrl },
            storedAt = { source, url -> storedManga(url, source.id) },
            webUrl = { source, path -> webUrl(source, path) },
        ).also { matches[text] = it }
    }

    private fun webUrl(source: HttpSource, path: String) = source.mangaUrlAt(path).orEmpty()

    /**
     * The series at [path] and the chapter paths its page gives, or null when the page is not one: no title
     * or no chapters.
     */
    private suspend fun series(source: HttpSource, path: String): Pair<Manga, List<String>>? = runCatchingCancellable {
        val update = source.getMangaUpdate(
            SManga.create().apply { url = path },
            chapters = emptyList(),
            fetchDetails = true,
            fetchChapters = true,
        )
        val title = runCatching { update.manga.title }.getOrNull()
        if (title.isNullOrBlank() || update.chapters.isEmpty()) return@runCatchingCancellable null
        update.manga.apply { url = path }.toDomainManga(source.id) to update.chapters.map { it.url }
    }.getOrNull()
}
