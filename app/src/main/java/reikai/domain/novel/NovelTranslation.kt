package reikai.domain.novel

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * A novel's own translation switch, in its viewer flags beside its rendering mode: on, off, or none set to follow
 * the global "translate novels not in your language". A merged series' members share it through the group's
 * viewer-flag writer.
 */
object NovelTranslation {
    const val MASK = 0x00000C00L
    private const val ON = 0x400L
    private const val OFF = 0x800L

    // Listeners only count switches, so a burst past the buffer loses nothing they need
    private val written = MutableSharedFlow<Long>(extraBufferCapacity = 64)

    /** [announce]'s id for a write that reached every novel, as Settings' reset does. */
    const val EVERY_NOVEL = -1L

    /** A novel whose own switch was written, by id: what it translates changed, which translation's queue counts. */
    val switched: Flow<Long> = written

    /**
     * Called by every writer of the switch's bits: SetNovelViewerFlags, a merged group's gather, a group handing its
     * reader settings over, and Settings' reset ([EVERY_NOVEL]). A novel edit that copies the flags unchanged need not.
     */
    internal fun announce(novelId: Long) {
        val _ = written.tryEmit(novelId)
    }

    /** The novel's own choice, or null to follow the global switch. */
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
}
