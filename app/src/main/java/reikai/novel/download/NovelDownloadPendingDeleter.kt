package reikai.novel.download

import android.content.Context
import androidx.core.content.edit
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.util.lang.Hash
import reikai.data.recovery.DatabaseRecovery
import reikai.domain.novel.model.NovelChapter

/**
 * Novel chapters queued for deletion when the reader closes, the novel twin of Mihon's
 * [eu.kanade.tachiyomi.data.download.DownloadPendingDeleter], pinned by
 * [reikai.domain.reader.chapterToDeleteBehind], which picks the chapter both readers queue. Persisted
 * so a queue a process death cut short is deleted on the next close. A fingerprint binds the id to the
 * same novel and address without storing the address. The queue never travels in a backup.
 */
@Inject
@SingleIn(AppScope::class)
class NovelDownloadPendingDeleter(context: Context) {

    // Chapter ids from an earlier database cannot authorize a download or deletion.
    private val preferences by lazy {
        context.getSharedPreferences(DatabaseRecovery.queueStore("novel_chapters_to_delete"), Context.MODE_PRIVATE)
    }

    @Synchronized
    fun addChapters(chapters: List<NovelChapter>) {
        preferences.edit { chapters.forEach { putString(it.id.toString(), it.deletionFingerprint()) } }
    }

    /** A legacy id alone cannot authorize a deletion after a relink. */
    @Synchronized
    fun takePendingChapters(): Map<Long, String> {
        val entries = buildMap {
            for ((key, value) in preferences.all) {
                val id = key.toLongOrNull() ?: continue
                if (value is String) put(id, value)
            }
        }
        preferences.edit { clear() }
        return entries
    }
}

internal fun NovelChapter.deletionFingerprint() = Hash.sha256("$novelId\u0000$url")
