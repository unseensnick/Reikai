package reikai.presentation.details

import android.content.Context
import android.content.Intent
import reikai.domain.entry.EntryId
import reikai.domain.novel.NovelRepository
import reikai.navigation.ReaderReturn
import reikai.presentation.reader.putEntryId
import reikai.util.MainActivityTarget
import reikai.util.toOwnTask
import tachiyomi.core.common.Constants
import tachiyomi.core.common.util.lang.withIOContext

// The intents that open a series' details through MainActivity. Each sets only the route; callers add
// their own flags, categories and notification extras.

internal const val ACTION_OPEN_LINK_DETAILS = "reikai.details.OPEN_LINK"

internal fun linkedDetailsIntent(context: Context, entry: EntryId, back: ReaderReturn): Intent =
    Intent(context, MainActivityTarget::class.java).setAction(ACTION_OPEN_LINK_DETAILS).putEntryId(entry)
        .putExtra(EXTRA_RETURN_NOVEL, back.novelId)
        .putExtra(EXTRA_RETURN_CHAPTER, back.chapterId)
        .putExtra(EXTRA_RETURN_SOURCE_SCOPED, back.sourceScoped)
        .apply { back.position?.let { putExtra(EXTRA_RETURN_POSITION, it) } }
        .putExtra(EXTRA_RETURN_PREVIEW, back.preview)
        .toOwnTask()

/** The reader a [linkedDetailsIntent] came from, or null when it names none. */
internal fun Intent.readerReturn(): ReaderReturn? {
    val novelId = getLongExtra(EXTRA_RETURN_NOVEL, -1L).takeIf { it > 0L } ?: return null
    val chapterId = getLongExtra(EXTRA_RETURN_CHAPTER, -1L).takeIf { it > 0L } ?: return null
    return ReaderReturn(
        novelId,
        chapterId,
        getBooleanExtra(EXTRA_RETURN_SOURCE_SCOPED, false),
        getLongExtra(EXTRA_RETURN_POSITION, -1L).takeIf { hasExtra(EXTRA_RETURN_POSITION) },
        getBooleanExtra(EXTRA_RETURN_PREVIEW, false),
    )
}

private const val EXTRA_RETURN_NOVEL = "reikai.details.return_novel"
private const val EXTRA_RETURN_CHAPTER = "reikai.details.return_chapter"
private const val EXTRA_RETURN_SOURCE_SCOPED = "reikai.details.return_source_scoped"
private const val EXTRA_RETURN_POSITION = "reikai.details.return_position"
private const val EXTRA_RETURN_PREVIEW = "reikai.details.return_preview"

fun mangaDetailsIntent(context: Context, mangaId: Long): Intent =
    Intent(context, MainActivityTarget::class.java)
        .setAction(Constants.SHORTCUT_MANGA)
        .putExtra(Constants.MANGA_EXTRA, mangaId)

fun novelDetailsIntent(context: Context, novelId: Long): Intent =
    Intent(context, MainActivityTarget::class.java)
        .setAction(Constants.SHORTCUT_NOVEL)
        .putExtra(Constants.NOVEL_EXTRA, novelId)

/** The novel a [novelDetailsIntent] opens, or null when it names none, as manga's intent names its id. */
fun Intent.novelToOpen(): EntryId.Novel? =
    getLongExtra(Constants.NOVEL_EXTRA, -1L).takeIf { it > 0L }?.let(EntryId::Novel)

/**
 * The novel an intent an older build wrote (a pinned widget, a posted notification) opens, by the source and
 * url it carries, read back only to a novel this device has saved: MainActivity is exported, so any app can
 * send one, and no url it sends is ever fetched unless a row already holds it.
 */
suspend fun Intent.legacyNovelToOpen(novels: NovelRepository): EntryId.Novel? {
    val source = getStringExtra(Constants.NOVEL_SOURCE_EXTRA) ?: return null
    val url = getStringExtra(Constants.NOVEL_URL_EXTRA) ?: return null
    val stored = withIOContext { novels.getByUrlAndSource(url, source) } ?: return null
    return EntryId.Novel(stored.id)
}
