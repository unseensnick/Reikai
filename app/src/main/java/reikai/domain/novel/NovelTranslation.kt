package reikai.domain.novel

/**
 * A novel's own translation switch, in its viewer flags beside its rendering mode: on, off, or none set to follow
 * the global "translate novels not in your language". A merged series' members share it through the group's
 * viewer-flag writer.
 */
object NovelTranslation {
    const val MASK = 0x00000C00L
    private const val ON = 0x400L
    private const val OFF = 0x800L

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
