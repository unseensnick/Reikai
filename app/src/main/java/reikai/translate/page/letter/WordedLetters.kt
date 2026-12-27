package reikai.translate.page.letter

import reikai.translate.page.PageRegion
import reikai.translate.page.erase.Letter

/**
 * The words a page or a seam's band letters: [letters], in the spelling a merged series prefers, laid by [lay], where a
 * cramped one takes its shorter English, or else the engine's own spelling where that fits. [regions] hold the engine's
 * words, as each is [spelled]. Decided a region at a time and from the band alone, so both pages of a seam lay one
 * drawing of it.
 */
internal class WordedLetters(
    private val letters: List<Letter>,
    private val regions: List<PageRegion>,
    private val spelled: (PageRegion) -> PageRegion,
    private val lay: (List<Letter>) -> Lettering.Laid,
) {
    private val laid = lay(letters)

    // The engine's own words laid too, where a spelling changed any
    private val own = letters.map(::inOwnWords).let { if (it == letters) laid else lay(it) }

    /**
     * The engine's English of each line cramped in its own words with no shorter one kept, asked about as in a series
     * alone, so a spelling makes no question. Not one of words already settled ([PageRegion.keptWords]).
     */
    val cramped: List<String> = own.cramped.map(regions::get).filter { !it.keptWords && it.shorter == null }
        .map { it.lettering }

    /** The lines to draw, a cramped one with nothing kept or in [shorter] and no room in either spelling as laid. */
    fun lines(shorter: Map<String, String>): List<LetterLine> {
        val worded = letters.map { l ->
            val i = l.from.singleOrNull()?.takeIf { it in laid.cramped } ?: return@map l
            val region = regions[i]
            val short = region.shorter ?: shorter[region.lettering]
            when {
                // Only as its line is, whose spelling alone a page's key tells
                short != null && l.lettering == region.lettering -> l.copy(lettering = short)
                short != null -> l.copy(lettering = spelled(region.copy(lettering = short)).lettering)
                i !in own.cramped -> l.copy(lettering = region.lettering)
                else -> l
            }
        }
        return if (worded == letters) laid.lines else lay(worded).lines
    }

    // A name plate's line is only a part of its region's words, and never cramped, so it stays as spelled
    private fun inOwnWords(letter: Letter): Letter {
        val from = letter.from.map(regions::get)
        if (letter.ownSize || from.all { spelled(it).lettering == it.lettering }) return letter
        val words = from.singleOrNull()?.lettering ?: from.joinToString(" ") { it.lettering.trim() }
        return letter.copy(lettering = words)
    }
}
