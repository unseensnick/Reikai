package reikai.data.notification

import android.content.Context
import android.content.Intent
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.util.lang.Hash
import reikai.domain.entry.EntryId
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.presentation.reader.putEntryId
import reikai.presentation.reader.readEntryId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga

private const val CHAPTER_IDS = "reikai.notice.chapters"
private const val NOTICE = "reikai.notice."

// A source can assign another release the same address after SQLite has recycled its id.
private class PostedChapter(
    val id: Long,
    val url: String,
    val fetched: Long,
    val number: Double,
    val name: String,
    val group: String?,
)

private fun Chapter.posted() =
    PostedChapter(id, url, dateFetch.toEpochMilliseconds(), chapterNumber, name, scanlator)

private fun NovelChapter.posted() =
    PostedChapter(id, url, dateFetch.toEpochMilliseconds(), chapterNumber, name, scanlator)

// Categories participate in PendingIntent identity. A second notice cannot rewrite the first
// one's targets. Keep only one digest, since the addresses of a large batch can overflow an intent.
private fun noticeKey(entry: EntryId, source: String, seriesUrl: String, chapters: List<PostedChapter>): String {
    val key = buildString {
        append(entry.contentType).append(':').append(entry.rawId)
        append(':').append(source.length).append(':').append(source)
        append(':').append(seriesUrl.length).append(':').append(seriesUrl)
        for (chapter in chapters) {
            append(':').append(chapter.id).append(':').append(chapter.fetched).append(':').append(chapter.number)
            append(':').append(chapter.url.length).append(':').append(chapter.url)
            append(':').append(chapter.name.length).append(':').append(chapter.name)
            append(':').append(chapter.group?.length ?: 0).append(':').append(chapter.group.orEmpty())
        }
    }
    return NOTICE + Hash.sha256(key)
}

internal fun Intent.putNoticeChapters(manga: Manga, chapters: List<Chapter>) =
    putNoticeChapters(EntryId.Manga(manga.id), manga.source.toString(), manga.url, chapters.map { it.posted() })

internal fun Intent.putNoticeChapters(novel: Novel, chapters: List<NovelChapter>) =
    putNoticeChapters(EntryId.Novel(novel.id), novel.source, novel.url, chapters.map { it.posted() })

private fun Intent.putNoticeChapters(
    entry: EntryId,
    source: String,
    seriesUrl: String,
    chapters: List<PostedChapter>,
) {
    val _ = putEntryId(entry)
    putExtra(CHAPTER_IDS, LongArray(chapters.size) { chapters[it].id })
    addCategory(noticeKey(entry, source, seriesUrl, chapters))
}

internal fun Intent.copyNoticeFrom(original: Intent) {
    val _ = original.readEntryId()?.let { putEntryId(it) }
    original.getLongArrayExtra(CHAPTER_IDS)?.let { putExtra(CHAPTER_IDS, it) }
    original.categories?.singleOrNull { it.startsWith(NOTICE) }?.let { addCategory(it) }
}

// SQLite can reuse both the series and chapter ids. Only an intact batch in its original
// source and series may launch the reader, mark a row or start a download.
@Inject
class ChapterNotice(
    private val getManga: GetManga,
    private val chapters: ChapterRepository,
    private val novels: NovelRepository,
    private val novelChapters: NovelChapterRepository,
) {
    suspend fun manga(intent: Intent): Pair<Manga, List<Chapter>>? {
        val entry = intent.readEntryId() as? EntryId.Manga ?: return null
        val manga = getManga.await(entry.rawId) ?: return null
        val selected = intent.select(chapters.getChapterByMangaId(entry.rawId), Chapter::id) ?: return null
        if (selected.any { it.mangaId != manga.id }) return null
        val key = noticeKey(entry, manga.source.toString(), manga.url, selected.map { it.posted() })
        return if (intent.hasCategory(key)) manga to selected else null
    }

    suspend fun novel(intent: Intent): List<NovelChapter>? {
        val entry = intent.readEntryId() as? EntryId.Novel ?: return null
        val novel = novels.getById(entry.rawId) ?: return null
        val selected = intent.select(novelChapters.getByNovelId(entry.rawId), NovelChapter::id) ?: return null
        if (selected.any { it.novelId != novel.id }) return null
        val key = noticeKey(entry, novel.source, novel.url, selected.map { it.posted() })
        return selected.takeIf { intent.hasCategory(key) }
    }

    private fun <T : Any> Intent.select(current: List<T>, id: (T) -> Long): List<T>? {
        val ids = getLongArrayExtra(CHAPTER_IDS)?.takeIf { it.isNotEmpty() } ?: return null
        val byId = current.associateBy(id)
        return ids.map { byId[it] ?: return null }
    }

    suspend fun reader(context: Context, intent: Intent): Intent? = when (intent.readEntryId()) {
        is EntryId.Manga -> manga(intent)?.second?.singleOrNull()?.let {
            ReaderActivity.newIntent(context, it.mangaId, it.id, sourceScoped = true)
        }
        is EntryId.Novel -> novel(intent)?.singleOrNull()?.let {
            ReaderActivity.newNovelIntent(context, it.novelId, it.id, sourceScoped = true)
        }
        null -> null
    }
}
