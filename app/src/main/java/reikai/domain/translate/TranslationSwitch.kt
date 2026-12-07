package reikai.domain.translate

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
}
