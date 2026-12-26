package reikai.translate

import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType

/**
 * A change that may alter how chapters are planned, and which chapters it [reaches]: the readers plan again only the
 * chapters they show that it reaches, and the queue wakes its held ones.
 */
sealed interface Replan {
    fun reaches(series: EntryId): Boolean

    /** A global setting, a language model, or an engine starting or stopping to charge. */
    data object All : Replan {
        override fun reaches(series: EntryId) = true
    }

    /**
     * A language model landing or failing, or an engine starting or stopping to charge: it decides no answer, only
     * whether one may be asked, so a chapter already translated plans the same; a reader draws again only one shown
     * short of translated.
     */
    data object Readiness : Replan {
        override fun reaches(series: EntryId) = true
    }

    /** A page setting or the page models, which decide no novel's plan. */
    data class Type(val type: StoredType) : Replan {
        override fun reaches(series: EntryId) = series.storedType == type
    }

    /** One series' own settings, glossary or epoch; a glossary's change also reaches the [group] its names show in. */
    data class Series(val series: EntryId, val group: List<EntryId> = listOf(series)) : Replan {
        override fun reaches(series: EntryId) = series in group
    }

    /**
     * [chapter] was translated whole. It changes no plan, so it reaches none; a reader showing the chapter short of
     * translated draws it again, from what is now kept.
     */
    data class Finished(val chapter: ChapterKey) : Replan {
        override fun reaches(series: EntryId) = false
    }

    /**
     * Translate again or Delete translation ended [chapters]' answers. It changes no plan, so it reaches none; a reader
     * showing one draws its originals and runs it again, as no stamp or epoch marks the change any more.
     */
    data class Ended(val chapters: Set<ChapterKey>) : Replan {
        override fun reaches(series: EntryId) = false
    }
}
