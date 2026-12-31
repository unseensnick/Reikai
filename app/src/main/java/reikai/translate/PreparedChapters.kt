package reikai.translate

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.NovelChapter
import reikai.novel.content.NovelChapterContent
import reikai.novel.download.NovelDownloadManager
import reikai.novel.install.LnPluginInstaller
import reikai.novel.source.NovelChapterTextCache
import reikai.novel.source.NovelChapterTextLoader
import reikai.novel.source.NovelSourceManager

/**
 * A chapter read and run through the stages before translation, as the reader runs them, for work away from the
 * reader (the background queue, a translated export), so it makes the same units an open chapter does and nothing
 * is paid for twice. A loader per chapter, since a loader's source cache and missing-plugin retry are one session's.
 */
@Inject
@SingleIn(AppScope::class)
class PreparedChapters(
    private val context: Context,
    private val novels: NovelRepository,
    private val sources: NovelSourceManager,
    private val installer: LnPluginInstaller,
    private val novelPreferences: NovelPreferences,
    private val textCache: NovelChapterTextCache,
    private val downloads: () -> NovelDownloadManager,
) {
    suspend fun of(chapter: NovelChapter): NovelChapterContent =
        // The stages before translation do not depend on the renderer, so the novel's own mode is not read
        loader().prepared(chapter, own = null).content

    /** [chapter] prepared from [raw], its text already read, so nothing is fetched even if the copy is gone since. */
    suspend fun of(chapter: NovelChapter, raw: String): NovelChapterContent =
        loader().preparedFrom(chapter, own = null, raw = raw, baseUrl = null).content

    private fun loader() = NovelChapterTextLoader(
        context = context,
        novelRepo = novels,
        sourceManager = sources,
        installer = installer,
        preferences = novelPreferences,
        textCache = textCache,
        readDownloaded = { novel, row, fromSource -> downloads().getChapterText(novel, row, fromSource) },
    )
}
