package eu.kanade.domain.track.store

import android.content.Context
import androidx.core.content.edit
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import logcat.LogPriority
import reikai.domain.track.titleKey
import tachiyomi.core.common.util.system.logcat

// RK --> open over a named file, so the novel queue (NovelDelayedTrackingStore) is this store too
@SingleIn(AppScope::class)
open class DelayedTrackingStore(context: Context, name: String) {

    @Inject
    constructor(context: Context) : this(context, "tracking_queue")
    // RK <--

    /**
     * Preference file where queued tracking updates are stored.
     */
    private val preferences by lazy { context.getSharedPreferences(name, Context.MODE_PRIVATE) } // RK

    // RK --> an entry names the title it is for ([titleKey]), since a row keeps its id when another title is bound
    // to it and SQLite gives a deleted row's id out again. It is written before the push it belongs to, so an
    // unread or an edit made meanwhile finds it here. Upstream keeps a bare chapter, only of a push that failed.

    /** How often each row was added to, so a change worked out from an older entry is not made to a newer one. */
    private val revisions = HashMap<Long, Int>()

    /** Queues [lastChapterRead] unless as much waits for [title] already. What waits for another title goes. */
    @Synchronized
    fun add(trackId: Long, lastChapterRead: Double, title: String) {
        val previous = waiting(trackId)
        if (previous != null && previous.isFor(title) && previous.chapter >= lastChapterRead) {
            revise(trackId)
        } else {
            replace(trackId, lastChapterRead, title)
        }
    }

    /** Queues [lastChapterRead] even in place of a higher one. */
    @Synchronized
    fun replace(trackId: Long, lastChapterRead: Double, title: String) {
        if (lastChapterRead <= 0) return
        logcat(LogPriority.DEBUG) { "Queuing track item: $trackId, last chapter read: $lastChapterRead" }
        revise(trackId)
        put(trackId, lastChapterRead, title)
    }

    @Synchronized
    fun remove(trackId: Long) {
        preferences.edit {
            remove(trackId.toString())
        }
    }

    /** What waits for [trackId], whichever title it is for, or null when nothing does. */
    @Synchronized
    fun waiting(trackId: Long): Waiting? = when (val stored = preferences.all[trackId.toString()]) {
        // As queued before an entry named its title; by way of text, or 10.1 reads back a little above itself
        is Float -> Waiting(stored.toString().toDouble(), title = null, revisions[trackId])
        is String -> Waiting(
            stored.substringBefore(' ').toDouble(),
            stored.substringAfter(' ', "").ifEmpty { null },
            revisions[trackId],
        )
        else -> null
    }

    /** Drops what waits for [trackId] unless it is ahead of [chapter], in single precision, as some services count. */
    @Synchronized
    fun removeUpTo(trackId: Long, chapter: Double) {
        if ((waiting(trackId) ?: return).chapter.toFloat() <= chapter.toFloat()) remove(trackId)
    }

    /**
     * Lowers [seen] to [to], or drops it for null. False, changing nothing, when the entry is no longer the one
     * [seen], as after a chapter read meanwhile.
     */
    @Synchronized
    fun lower(trackId: Long, seen: Waiting, to: Double?): Boolean {
        val now = waiting(trackId)
        if (now == null || now.chapter != seen.chapter || now.revision != seen.revision) return false
        when {
            to == null || to <= 0 -> remove(trackId)
            to < now.chapter -> put(trackId, to, now.title)
        }
        return true
    }

    /** Keeps what waits for [trackId] with its title when the service gave that title another id. */
    @Synchronized
    fun retitle(trackId: Long, from: String, to: String) {
        val waiting = waiting(trackId) ?: return
        if (from != to && waiting.title == from) put(trackId, waiting.chapter, to)
    }

    private fun revise(trackId: Long) {
        revisions[trackId] = (revisions[trackId] ?: 0) + 1
    }

    private fun put(trackId: Long, chapter: Double, title: String?) {
        preferences.edit { putString(trackId.toString(), listOfNotNull(chapter, title).joinToString(" ")) }
    }

    fun getItems(): List<DelayedTrackingItem> = preferences.all.keys.mapNotNull { key ->
        waiting(key.toLong())?.let { DelayedTrackingItem(key.toLong(), it.chapter.toFloat()) }
    }

    /** A null [title] is an entry an older version queued, which goes to whatever the row is bound to. */
    data class Waiting(val chapter: Double, val title: String?, val revision: Int?) {
        fun isFor(title: String) = this.title == null || this.title == title
    }
    // RK <--

    data class DelayedTrackingItem(
        val trackId: Long,
        val lastChapterRead: Float,
    )
}
