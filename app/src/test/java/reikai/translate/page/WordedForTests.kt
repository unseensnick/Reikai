package reikai.translate.page

import reikai.translate.page.erase.Letter
import reikai.translate.page.image.Box
import reikai.translate.page.letter.LetterLine
import reikai.translate.page.letter.Lettering
import reikai.translate.page.letter.WordedLetters

/** The words this drawing letters, a line to a region, where the lettering finds each that [isCramped] says cramped. */
internal fun PagePipeline.Drawing.worded(isCramped: (String) -> Boolean): WordedLetters {
    val letters = regions.map(spelled).mapIndexed { i, region ->
        Letter(region.lettering, Box(0, 0, 1, 1), 0.0, 0.0, 1, 0, 1.0, from = listOf(i))
    }
    return WordedLetters(letters, regions, spelled) { laid ->
        Lettering.Laid(
            laid.map { LetterLine(it.lettering, 0.0, 0.0, 1, outlined = false) },
            laid.filter { isCramped(it.lettering) }.map { it.from.single() },
        )
    }
}
