package reikai.data.novel

import eu.kanade.tachiyomi.network.HttpException
import mihon.domain.extension.model.ContentWarning
import reikai.novel.host.ChapterItem
import reikai.novel.host.SourceNovel
import reikai.novel.source.NovelExtensionFormat
import reikai.novel.source.NovelFilterState
import reikai.novel.source.NovelItemsPage
import reikai.novel.source.NovelListing
import reikai.novel.source.NovelSource
import java.io.IOException

/**
 * Page 1 comes from [parseNovel]; the rest from [parsePage]. More than one page makes it a paged source. A page in
 * [failingOnce] throws on its first fetch, as a flaky network does. [totalPages] is the count the parse reports, by
 * default the pages it has.
 */
internal class PagedSource(
    private val firstPage: List<ChapterItem>,
    private val otherPages: Map<String, List<ChapterItem>?> = emptyMap(),
    private val title: String = "Novel",
    private val summary: String? = null,
    private val genres: String? = null,
    private val cover: String? = null,
    private val failingOnce: MutableSet<String> = mutableSetOf(),
    private val totalPages: Int = otherPages.size + 1,
    /** Pages the site says do not exist, as some answer a request past the end. */
    private val notFound: Set<String> = emptySet(),
) : NovelSource {
    val fetchedPages = mutableListOf<String>()

    override val id = "src"
    override val name = "Source"
    override val version = "1.0.0"
    override val site = "https://src.example"
    override val lang = "en"
    override val iconUrl: String? = null
    override val format = NovelExtensionFormat.JS
    override val extensionName = "Source"
    override val contentWarning = ContentWarning.SAFE

    @IgnorableReturnValue
    override suspend fun parseNovel(novelPath: String) =
        SourceNovel(
            path = novelPath,
            name = title,
            summary = summary,
            genres = genres,
            cover = cover,
            chapters = firstPage,
            totalPages = totalPages,
        )

    override suspend fun parsePage(novelPath: String, page: String): SourceNovel {
        fetchedPages += page
        if (failingOnce.remove(page)) throw IOException("page $page timed out")
        if (page in notFound) throw IOException("plugin", HttpException(404))
        // A request past the end succeeds with []. An explicit null models a missing response field.
        return SourceNovel(path = novelPath, chapters = otherPages.getOrDefault(page, emptyList()))
    }

    override suspend fun parseChapter(chapterPath: String): String = unused()

    @IgnorableReturnValue
    override suspend fun browse(listing: NovelListing, page: Int, filters: NovelFilterState?): NovelItemsPage =
        unused()

    override suspend fun search(query: String, page: Int, filters: NovelFilterState?): NovelItemsPage = unused()

    private fun unused(): Nothing = throw UnsupportedOperationException("Not part of a refresh")
}
