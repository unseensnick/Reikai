package reikai.data.notification

import android.content.Context
import android.content.Intent
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.util.lang.Hash
import eu.kanade.tachiyomi.util.system.toast
import reikai.domain.entry.EntryId
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.presentation.reader.putEntryId
import reikai.presentation.reader.readEntryId
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.MR

private const val CHAPTER_IDS = "reikai.notice.chapters"
private const val CHAPTER_KEYS = "reikai.notice.keys"
private const val NOTICE = "reikai.notice."
private const val KEY_BYTES = 16
private const val MAX_KEYS = 8192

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
// one's targets. Earlier notifications carry only the digest of the whole batch.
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

private fun PostedChapter.key(entry: EntryId, source: String, seriesUrl: String): ByteArray =
    noticeKey(entry, source, seriesUrl, listOf(this)).removePrefix(NOTICE).take(KEY_BYTES * 2).hexToByteArray()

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
    // Bound the extra payload to 128 KiB. Single taps and larger batches keep the original format.
    if (chapters.size in 2..MAX_KEYS) {
        val keys = ByteArray(chapters.size * KEY_BYTES)
        chapters.forEachIndexed { i, chapter ->
            chapter.key(entry, source, seriesUrl).copyInto(keys, i * KEY_BYTES)
        }
        putExtra(CHAPTER_KEYS, keys)
        addCategory(NOTICE + Hash.sha256(keys))
    } else {
        addCategory(noticeKey(entry, source, seriesUrl, chapters))
    }
}

internal fun Intent.copyNoticeFrom(original: Intent) {
    val _ = original.readEntryId()?.let { putEntryId(it) }
    original.getLongArrayExtra(CHAPTER_IDS)?.let { putExtra(CHAPTER_IDS, it) }
    original.getByteArrayExtra(CHAPTER_KEYS)?.let { putExtra(CHAPTER_KEYS, it) }
    original.categories?.singleOrNull { it.startsWith(NOTICE) }?.let { addCategory(it) }
}

internal suspend fun Intent.reportSkippedChapters(context: Context, matched: Int) {
    if (matched != getLongArrayExtra(CHAPTER_IDS)?.size) {
        withUIContext { context.toast(MR.strings.recovery_notice_skipped) }
    }
}

// SQLite can reuse both ids. Validate each posted release against its original source and series.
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
        val selected = intent.select(
            entry,
            manga.source.toString(),
            manga.url,
            chapters.getChapterByMangaId(entry.rawId),
            Chapter::id,
            Chapter::posted,
        ) ?: return null
        if (selected.any { it.mangaId != manga.id }) return null
        return manga to selected
    }

    suspend fun novel(intent: Intent): List<NovelChapter>? {
        val entry = intent.readEntryId() as? EntryId.Novel ?: return null
        val novel = novels.getById(entry.rawId) ?: return null
        val selected = intent.select(
            entry,
            novel.source,
            novel.url,
            novelChapters.getByNovelId(entry.rawId),
            NovelChapter::id,
            NovelChapter::posted,
        ) ?: return null
        if (selected.any { it.novelId != novel.id }) return null
        return selected
    }

    private fun <T : Any> Intent.select(
        entry: EntryId,
        source: String,
        seriesUrl: String,
        current: List<T>,
        id: (T) -> Long,
        posted: (T) -> PostedChapter,
    ): List<T>? {
        val ids = getLongArrayExtra(CHAPTER_IDS)?.takeIf { it.isNotEmpty() } ?: return null
        val byId = current.associateBy(id)
        val keys = getByteArrayExtra(CHAPTER_KEYS)
        if (keys == null) {
            val selected = ids.map { byId[it] ?: return null }
            return selected.takeIf { hasCategory(noticeKey(entry, source, seriesUrl, selected.map(posted))) }
        }
        if (ids.size !in 2..MAX_KEYS || keys.size != ids.size * KEY_BYTES ||
            !hasCategory(NOTICE + Hash.sha256(keys))
        ) {
            return null
        }
        return buildList<T> {
            ids.forEachIndexed { i, chapterId ->
                val row = byId[chapterId] ?: return@forEachIndexed
                val expected = posted(row).key(entry, source, seriesUrl)
                if (expected.indices.all { keys[i * KEY_BYTES + it] == expected[it] }) add(row)
            }
        }.ifEmpty { null }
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
