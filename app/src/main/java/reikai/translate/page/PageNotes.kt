package reikai.translate.page

import eu.kanade.tachiyomi.util.lang.Hash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import reikai.translate.KeptNote
import reikai.translate.TranslationRun
import kotlin.coroutines.CoroutineContext

/** The notes [run]'s chapter holds of its kept pages ([KeptNote]), read once for the parts a run is fed. */
internal class PageNotes private constructor(
    private val run: MangaPageTranslator.Plan.Run,
    private val notes: Map<String, String>,
    private val hashing: CoroutineContext,
) {
    /** [part], whose original is [image], found too where an engine, prompt or language since changed kept its page. */
    suspend fun on(part: MangaPart, image: ByteArray): MangaPart {
        val hash = withContext(hashing) { Hash.sha256(image) }
        val note = notes[KeptNote.ofPage(hash, cleaned = run.mode == PageMode.OVERLAID)]
        return part.noted(hash, KeptNote.of(note), underOf(run))
    }

    companion object {
        /** Null while the folder cannot tell, when no page may be read anew: it may be kept there. */
        suspend fun of(
            run: MangaPageTranslator.Plan.Run,
            runs: TranslationRun,
            hashing: CoroutineContext = Dispatchers.Default,
        ): PageNotes? = runs.notesOf(run.text)?.let { PageNotes(run, it, hashing) }

        /** What [run]'s pages are read under, but for the glossary and what only draws them. */
        fun underOf(run: MangaPageTranslator.Plan.Run) =
            KeptNote.underOf(run.text, listOf(run.readerKey, run.led.toString(), run.mode.name))
    }
}
