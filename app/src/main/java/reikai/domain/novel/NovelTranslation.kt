package reikai.domain.novel

import reikai.domain.translate.TranslationSwitch

/**
 * A novel's own translation switch, in its viewer flags beside its rendering mode: on, off, or none set to follow
 * the global "translate novels not in your language". A merged series' members share it through the group's
 * viewer-flag writer.
 */
object NovelTranslation {
    const val MASK = TranslationSwitch.MASK

    /** The novel's own choice, or null to follow the global switch. */
    fun ofFlags(flags: Long): Boolean? = TranslationSwitch.ofFlags(flags)

    fun flagOf(on: Boolean?): Long = TranslationSwitch.flagOf(on)
}
