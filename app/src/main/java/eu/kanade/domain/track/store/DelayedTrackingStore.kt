package eu.kanade.domain.track.store

import android.content.Context
import androidx.core.content.edit
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import logcat.LogPriority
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

    @Synchronized // RK: a failed push adds while the next one clears
    fun add(trackId: Long, lastChapterRead: Double) {
        val previousLastChapterRead = preferences.getFloat(trackId.toString(), 0f)
        if (lastChapterRead > previousLastChapterRead) {
            logcat(LogPriority.DEBUG) { "Queuing track item: $trackId, last chapter read: $lastChapterRead" }
            preferences.edit {
                putFloat(trackId.toString(), lastChapterRead.toFloat())
            }
        }
    }

    @Synchronized // RK
    fun remove(trackId: Long) {
        preferences.edit {
            remove(trackId.toString())
        }
    }

    // RK -->

    /** The progress waiting for [trackId], or null when none is. */
    fun waiting(trackId: Long): Double? =
        preferences.getFloat(trackId.toString(), 0f).takeIf { it > 0f }?.toDouble()

    /** Drops what waits for [trackId] unless it is ahead of [chapter], compared as it is kept, in single precision. */
    @Synchronized
    fun removeUpTo(trackId: Long, chapter: Double) {
        if ((waiting(trackId) ?: return) <= chapter.toFloat()) remove(trackId)
    }

    /** Replaces the [from] waiting for [trackId] with [to], or drops it for null; anything ahead of either stays. */
    @Synchronized
    fun lower(trackId: Long, from: Double, to: Double?) {
        if (to != null && to.toFloat() >= from.toFloat()) return
        removeUpTo(trackId, from)
        to?.let { add(trackId, it) }
    }
    // RK <--

    fun getItems(): List<DelayedTrackingItem> {
        return preferences.all.mapNotNull {
            DelayedTrackingItem(
                trackId = it.key.toLong(),
                lastChapterRead = it.value.toString().toFloat(),
            )
        }
    }

    data class DelayedTrackingItem(
        val trackId: Long,
        val lastChapterRead: Float,
    )
}
