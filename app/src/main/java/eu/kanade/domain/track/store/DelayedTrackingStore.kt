package eu.kanade.domain.track.store

import android.content.Context
import androidx.core.content.edit
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import reikai.domain.track.titleKey
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.track.model.TrackDate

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

    private val lock = Mutex()

    /**
     * Runs [block], a change of the queue together with the reads or the write of the rows it goes by, on its own:
     * a push must not see a chapter whose unread is still being worked out, nor a row without the title change of
     * what waits for it. Never around a service's answer, and not re-entrant.
     */
    suspend fun <T> settled(block: suspend () -> T): T = lock.withLock { block() }

    private data class Read(val order: Int, val chapter: Double)

    @Volatile
    private var order = 0

    /** What was read for each row's title in this process, without those a later and higher one covers. */
    private val reads = HashMap<Long, List<Read>>()

    /** This moment, for [keepSince]. */
    fun mark(): Int = order

    /** Queues [lastChapterRead], or keeps a higher one waiting for [title]. What waits for another title goes. */
    fun add(trackId: Long, lastChapterRead: Double, title: String, readDate: TrackDate? = null) {
        if (lastChapterRead <= 0) return
        val previous = waiting(trackId)?.takeIf { it.isFor(title) }
            ?: return replace(trackId, lastChapterRead, title, readDate)
        reads[trackId] = reads[trackId].orEmpty().filter { it.chapter > lastChapterRead } +
            Read(++order, lastChapterRead)
        put(
            trackId,
            Waiting(
                chapter = maxOf(previous.chapter, lastChapterRead),
                title = title,
                firstRead = previous.firstRead ?: readDate,
                lastRead = if (lastChapterRead > previous.chapter) readDate else previous.lastRead,
            ),
        )
    }

    /**
     * Queues [lastChapterRead] even in place of a higher one. [isReread] says it was read again in the reader below the
     * row's own progress, on a service that follows rereads, or it would pass for a push that came too late.
     */
    fun replace(
        trackId: Long,
        lastChapterRead: Double,
        title: String,
        readDate: TrackDate? = null,
        isReread: Boolean = false,
    ) {
        if (lastChapterRead <= 0) return
        logcat(LogPriority.DEBUG) { "Queuing track item: $trackId, last chapter read: $lastChapterRead" }
        reads[trackId] = listOf(Read(++order, lastChapterRead))
        val firstRead = waiting(trackId)?.takeIf { it.isFor(title) }?.firstRead ?: readDate
        put(trackId, Waiting(lastChapterRead, title, firstRead, lastRead = readDate, isReread))
    }

    fun remove(trackId: Long) {
        reads.remove(trackId)
        preferences.edit {
            remove(trackId.toString())
            remove(firstReadKey(trackId))
            remove(lastReadKey(trackId))
            remove(rereadKey(trackId))
        }
    }

    /** What waits for [trackId], whichever title it is for, or null when nothing does. */
    fun waiting(trackId: Long): Waiting? = when (val stored = preferences.all[trackId.toString()]) {
        // As queued before an entry named its title; by way of text, or 10.1 reads back a little above itself
        is Float -> Waiting(stored.toString().toDouble(), title = null, firstRead = null, lastRead = null)
        is String -> Waiting(
            stored.substringBefore(' ').toDouble(),
            stored.substringAfter(' ', "").ifEmpty { null },
            firstRead = date(firstReadKey(trackId)),
            lastRead = date(lastReadKey(trackId)),
            isReread = preferences.getBoolean(rereadKey(trackId), false),
        )
        else -> null
    }

    /**
     * The rows with something waiting for [title], [trackId] among them. A migration leaves the old series its
     * row and two sources tracked apart keep one each, so what waits need not be on the row a series shows.
     * An older version's entry, which names no title, is found by its row alone.
     */
    fun rowsWaitingFor(trackId: Long, title: String): List<Long> = preferences.all.keys.mapNotNull { it.toLongOrNull() }
        .filter { it == trackId || waiting(it)?.title == title }

    /** Drops what waits for [trackId] unless it is ahead of [chapter], in single precision, as some services count. */
    fun removeUpTo(trackId: Long, chapter: Double) {
        if ((waiting(trackId) ?: return).chapter.toFloat() <= chapter.toFloat()) remove(trackId)
    }

    /** Lowers what waits for [trackId] to [to], or drops it for null. */
    fun lower(trackId: Long, to: Double?) {
        val waiting = waiting(trackId) ?: return
        if (to == null || to <= 0) return remove(trackId)
        reads[trackId] = reads[trackId].orEmpty().map { it.copy(chapter = minOf(it.chapter, to)) }
        // Lowered by an unread, it no longer is the chapter that was read again
        val isReread = waiting.isReread && to >= waiting.chapter
        put(trackId, waiting.copy(chapter = minOf(waiting.chapter, to), isReread = isReread))
    }

    /**
     * What was read below the highest chapter waiting, highest first. One can still be sent when a higher one cannot,
     * as when the edition changed during its push.
     */
    internal fun lowerReads(trackId: Long): List<Double> {
        val chapters = reads[trackId].orEmpty().map { it.chapter }.distinct().sortedDescending()
        val highest = waiting(trackId)?.chapter ?: return chapters
        return chapters.filter { it < highest }
    }

    /** Leaves for [trackId] only what was read after [mark], which can be lower than what waits. */
    fun keepSince(trackId: Long, mark: Int) {
        val newer = reads[trackId].orEmpty().filter { it.order > mark }
        lower(trackId, newer.maxOfOrNull { it.chapter })
    }

    /** Keeps what waits for [trackId] with its title when the service gave that title another id. */
    fun retitle(trackId: Long, from: String, to: String) {
        val waiting = waiting(trackId) ?: return
        if (from != to && waiting.title == from) put(trackId, waiting.copy(title = to))
    }

    private fun put(trackId: Long, waiting: Waiting) {
        preferences.edit {
            putString(trackId.toString(), listOfNotNull(waiting.chapter, waiting.title).joinToString(" "))
            // A null one is removed
            putString(firstReadKey(trackId), waiting.firstRead?.toString())
            putString(lastReadKey(trackId), waiting.lastRead?.toString())
            if (waiting.isReread) putBoolean(rereadKey(trackId), true) else remove(rereadKey(trackId))
        }
    }

    private fun date(key: String): TrackDate? = preferences.getString(key, null)?.let(TrackDate::parse)

    private fun firstReadKey(trackId: Long) = "${trackId}_first_read"

    private fun lastReadKey(trackId: Long) = "${trackId}_last_read"

    private fun rereadKey(trackId: Long) = "${trackId}_reread"

    fun getItems(): List<DelayedTrackingItem> = preferences.all.keys.mapNotNull { key ->
        val trackId = key.toLongOrNull() ?: return@mapNotNull null
        waiting(trackId)?.let { DelayedTrackingItem(trackId, it.chapter.toFloat()) }
    }

    /**
     * A null [title] is an entry an older version queued, which goes to whatever the row is bound to. [firstRead]
     * is when the first chapter waiting was read and [lastRead] when the highest was, which an unread that lowers
     * [chapter] leaves; both are null from an older version.
     */
    data class Waiting(
        val chapter: Double,
        val title: String?,
        val firstRead: TrackDate?,
        val lastRead: TrackDate?,
        /** Read again below the row's progress, to be sent all the same ([replace]). */
        val isReread: Boolean = false,
    ) {
        fun isFor(title: String) = this.title == null || this.title == title
    }
    // RK <--

    data class DelayedTrackingItem(
        val trackId: Long,
        val lastChapterRead: Float,
    )
}
