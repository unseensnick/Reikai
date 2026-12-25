package reikai.translate.page

import reikai.translate.KeptNote
import reikai.translate.TranslationRun

/** The notes [run]'s chapter holds of its kept pages ([KeptNote]), read once for the parts a run is fed. */
internal class PageNotes private constructor(
    private val run: MangaPageTranslator.Plan.Run,
    private val notes: Map<String, String>,
) {
    /** [part], found too where an engine, prompt or language since changed kept its page. */
    fun on(part: MangaPart): MangaPart {
        val note = notes[KeptNote.ofPage(part.index, part.image, cleaned = run.mode == PageMode.OVERLAID)]
        return part.noted(KeptNote.of(note), underOf(run))
    }

    companion object {
        /** Null while the folder cannot tell, when no page may be read anew: it may be kept there. */
        suspend fun of(run: MangaPageTranslator.Plan.Run, runs: TranslationRun): PageNotes? =
            runs.notesOf(run.text)?.let { PageNotes(run, it) }

        /** What [run]'s pages are read under, but for the glossary and what only draws them. */
        fun underOf(run: MangaPageTranslator.Plan.Run) =
            KeptNote.underOf(run.text, listOf(run.readerKey, run.led.toString(), run.mode.name))
    }
}
