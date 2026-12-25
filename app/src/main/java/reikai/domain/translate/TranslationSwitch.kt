package reikai.domain.translate

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import reikai.domain.entry.EntryId

/**
 * A series' own translation switch in its viewer flags, the same bits for a manga and a novel: on, off, or neither, to
 * follow its type's default ([TranslationPreferences.translateNovels], [TranslationPreferences.translateMangaPages]).
 * Neither type's own flags use these bits.
 */
object TranslationSwitch {
    const val MASK = 0x00000C00L
    private const val ON = 0x400L
    private const val OFF = 0x800L

    /** The series' own choice, or null to follow its type's default. */
    fun ofFlags(flags: Long): Boolean? = when (flags and MASK) {
        ON -> true
        OFF -> false
        else -> null
    }

    fun flagOf(on: Boolean?): Long = when (on) {
        true -> ON
        false -> OFF
        null -> 0L
    }

    /** Whether a series with [flags] is translated, its own switch over its type's [default]. */
    fun translates(flags: Long, default: Boolean): Boolean = ofFlags(flags) ?: default

    /** Whether a series with [flags] is shown as its original only because it follows its type's [default], off. */
    fun offByDefault(flags: Long, default: Boolean): Boolean = ofFlags(flags) == null && !default

    // Suspending rather than dropping past a buffer: a lost switch leaves a series' running chapter paying
    private val written = MutableSharedFlow<EntryId?>(extraBufferCapacity = 64)

    /** A series whose own switch was written, null for a write that reached every series, of either type. */
    val switched: Flow<EntryId?> = written

    /**
     * Runs [write], which may write [series]' switch bits and says whether it landed, then announces each if it did.
     * Every writer of the bits, either type, goes through here or [writingEverySeries], or a chapter of the series
     * running in the queue or a reader goes on under the old switch. A write in a transaction is wrapped with it, so it
     * is announced committed.
     */
    suspend fun writing(series: Collection<EntryId>, write: suspend () -> Boolean): Boolean =
        write().also { landed -> if (landed) series.forEach { written.emit(it) } }

    /**
     * As [writing], for a [write] that reaches every series. Announced even where it says it failed, since one type's
     * series may have been written before the other's failed.
     */
    suspend fun writingEverySeries(write: suspend () -> Boolean): Boolean = write().also { written.emit(null) }
}
