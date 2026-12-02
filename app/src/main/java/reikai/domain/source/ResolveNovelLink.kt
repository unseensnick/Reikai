package reikai.domain.source

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.cache.CoverCache
import reikai.data.novel.NovelChapterSyncRules
import reikai.data.novel.insertOpenedNovel
import reikai.data.novel.refreshNovelFromSource
import reikai.data.novel.sentName
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.ChapterNumberOverrideRepository
import reikai.domain.chapter.LocalChapterTombstones
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.novel.download.NovelDownloadManager
import reikai.novel.host.SourceNovel
import reikai.novel.source.NovelLink
import reikai.novel.source.NovelSource
import reikai.novel.source.NovelSourceManager
import reikai.util.runCatchingCancellable
import tachiyomi.domain.library.service.LibraryPreferences

/** What a shared link opens among novels: a stored novel, or a stored chapter. */
sealed interface NovelLinkTarget {
    data class Novel(val novelId: Long) : NovelLinkTarget
    data class Chapter(val novelId: Long, val chapterId: Long) : NovelLinkTarget
}

/**
 * Reads a shared link as a novel, one tier at a time so the deep-link screen can put the manga tiers
 * between them: a source's own link reading, then a stored row, then a checked guess from the address.
 * Text that is no link returns before any source is loaded. [ResolveMangaLink] is the manga twin, and
 * both keep their rules in [SharedLink].
 */
class ResolveNovelLink(
    private val loadedSources: suspend () -> List<NovelSource>,
    private val novelRepository: NovelRepository,
    private val novelChapterRepository: NovelChapterRepository,
    private val libraryPreferences: LibraryPreferences,
    private val syncRules: NovelChapterSyncRules,
    private val coverCache: CoverCache,
    // Built only by a chapter link's refresh, since building it reads the saved queue
    private val novelDownloadManager: () -> NovelDownloadManager,
) {

    // A novel screen opening is the sanctioned retry point for a plugin that failed to load.
    @Inject
    constructor(
        sourceManager: NovelSourceManager,
        novelRepository: NovelRepository,
        novelChapterRepository: NovelChapterRepository,
        libraryPreferences: LibraryPreferences,
        syncRules: NovelChapterSyncRules,
        coverCache: CoverCache,
        novelDownloadManager: () -> NovelDownloadManager,
    ) : this(
        {
            sourceManager.ensureLoaded()
            sourceManager.getAll()
        },
        novelRepository,
        novelChapterRepository,
        libraryPreferences,
        syncRules,
        coverCache,
        novelDownloadManager,
    )

    private var loaded: List<NovelSource>? = null

    // Loaded once for all three tiers, since each load retries every plugin that failed.
    private suspend fun sources() = loaded ?: loadedSources().also { loaded = it }

    suspend fun byHook(text: String): NovelLinkTarget? {
        if (SharedLink.parse(text) == null) return null
        for (source in sources()) {
            val link = source.links?.resolve(text.trim()) ?: continue
            return when (link) {
                is NovelLink.Novel -> novelTarget(source, link.path)
                is NovelLink.Chapter -> chapterTarget(source, link)
            }
        }
        return null
    }

    suspend fun byStoredRow(text: String): NovelLinkTarget? =
        single(text)?.stored?.let { NovelLinkTarget.Novel(it.id) }

    suspend fun byGuess(text: String): NovelLinkTarget? {
        // A stored match names nothing, so it is never guessed again.
        val match = single(text) ?: return null
        val first = match.named.firstOrNull() ?: return null
        val source = match.source
        val parsed = runCatchingCancellable { source.parseNovel(first) }.getOrNull() ?: return null
        if (!parsed.isANovel()) return null
        val path = SharedLink.spelling(match.named, parsed.chapters.orEmpty().map { it.path }) ?: return null
        val isBelow = SharedLink.isBelowTheSameEntry(path, parsed.name.orEmpty()) { parent ->
            runCatchingCancellable { source.parseNovel(parent) }.getOrNull()?.name
        }
        if (isBelow) return null
        val stored = insertOpenedNovel(
            parsed.copy(path = path),
            source.id,
            novelRepository,
            novelChapterRepository,
            libraryPreferences,
            syncRules,
            novelDownloadManager(),
        ) ?: return null
        return NovelLinkTarget.Novel(stored.id)
    }

    private val matches = HashMap<String, SharedLink.Match<NovelSource, Novel>?>()

    // A novel's stored value is its row, found by any spelling the link may be stored under. Kept per text,
    // since a stored-row miss is followed by a guess over the same match; a resolver serves one link screen.
    private suspend fun single(text: String) = if (text in matches) {
        matches[text]
    } else {
        SharedLink.parse(text)?.let { address ->
            address.matchOne(
                sources(),
                siteOf = { it.site },
                storedAt = { source, url -> novelRepository.getByUrlAndSource(url, source.id) },
                webUrl = { source, path -> source.webUrl(path, true) },
                canonicalEntry = { source -> address.forNovelSource(source.id, source.site) },
            )
        }.also { matches[text] = it }
    }

    // A page that is not a novel's still parses on many sites; a name and something to read is the bar.
    private fun SourceNovel.isANovel() = sentName != null && (!chapters.isNullOrEmpty() || totalPages > 1)

    private suspend fun novelTarget(source: NovelSource, path: String): NovelLinkTarget? =
        storedOrOpened(source, path)?.let { NovelLinkTarget.Novel(it.id) }

    // A stored row opens with no fetch; a fetch that fails answers nothing, so the next tier runs.
    private suspend fun storedOrOpened(source: NovelSource, path: String): Novel? =
        novelRepository.getByUrlAndSource(path, source.id)
            ?: runCatchingCancellable { opened(source, path) }.getOrNull()

    private suspend fun chapterTarget(source: NovelSource, link: NovelLink.Chapter): NovelLinkTarget? {
        val novel = storedOrOpened(source, link.novelPath) ?: return null
        val chapter = novelChapterRepository.getByUrlAndNovelId(link.chapterPath, novel.id)
            ?: runCatchingCancellable {
                val _ = refreshNovelFromSource(
                    novel,
                    source,
                    novelChapterRepository,
                    novelRepository,
                    libraryPreferences,
                    syncRules,
                    coverCache,
                    novelDownloadManager(),
                )
                novelChapterRepository.getByUrlAndNovelId(link.chapterPath, novel.id)
            }.getOrNull()
        return chapter?.let { NovelLinkTarget.Chapter(novel.id, it.id) } ?: NovelLinkTarget.Novel(novel.id)
    }

    private suspend fun opened(source: NovelSource, path: String): Novel? =
        insertOpenedNovel(
            source.parseNovel(path),
            source.id,
            novelRepository,
            novelChapterRepository,
            libraryPreferences,
            syncRules,
            novelDownloadManager(),
        )
}
