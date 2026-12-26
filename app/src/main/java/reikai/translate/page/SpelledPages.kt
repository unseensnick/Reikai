package reikai.translate.page

import eu.kanade.tachiyomi.util.lang.Hash
import reikai.domain.translate.NameSpellings
import reikai.translate.TranslationSegments
import reikai.translate.engine.TranslationFailure
import reikai.translate.respell

/**
 * A page's text as it is drawn in a merged series: each region's English in the series' spelling of a name, judged by
 * itself, so a strip's two pages spell the text across their seam alike. The page's record keeps the engine's.
 */
internal fun NameSpellings.spelled(regions: List<PageRegion>, to: String): List<PageRegion> {
    if (replaced.isEmpty()) return regions
    val spaced = TranslationSegments.isSpaced(to)
    return regions.map { it.copy(lettering = respell(it.lettering, spaced)) }
}

/**
 * [key] of a page or a seam's patch drawn with [regions], told apart only where a spelling changed one: any other is the
 * very file it would be unmerged, and a name learned since draws again the pages that hold it alone.
 */
internal fun NameSpellings.keyOf(key: String, regions: List<PageRegion>, to: String) = key + suffixOf(regions, to)

/** What [keyOf] adds, empty where no spelling changes a region. By each region's change, so one respelled as another
 *  already reads still counts, and in no order, as a seam's two pages list its regions each their own way. */
internal fun NameSpellings.suffixOf(regions: List<PageRegion>, to: String): String {
    val changed = regions.zip(spelled(regions, to)).filter { (own, drawn) -> own.lettering != drawn.lettering }
        .map { (own, drawn) -> own.lettering + "\u0000" + drawn.lettering }.distinct().sorted()
    if (changed.isEmpty()) return ""
    return SPELLED + Hash.sha256(changed.joinToString("\u0001")).take(SPELLED_LENGTH)
}

/** Whether [key] is [plain]'s page in another spelling. */
internal fun isSpelledFrom(plain: String, key: String) = key.startsWith(plain + SPELLED)

private const val SPELLED = "-"
private const val SPELLED_LENGTH = 8

/**
 * Shorter English for the cramped lines of a draw whose names [spellings] respelled. A line is asked for, kept and
 * reported by the engine's own words ([engineLines], by the line as drawn), so a merge asks for none again, and its
 * answer is respelled as drawn. A page only drawn anew in another spelling asks for nothing: [redrawn] lines take what
 * is [kept] of them, and one with nothing kept is laid as it is.
 */
internal class SpelledLines(
    private val asked: ShorterLines,
    private val kept: ShorterLines,
    private val engineLines: Map<String, String>,
    private val redrawn: Set<String>,
    private val spellings: NameSpellings,
    private val to: String,
) {
    val unstored get() = asked.unstored

    /** Why each of [lines] a page may still wait for has no answer ([ShorterLines.missing]). */
    fun missing(lines: Set<String>): Map<String, TranslationFailure?> =
        lines.map(::engineLine).toSet().let { own -> asked.missing.filterKeys { it in own } }

    suspend fun of(lines: List<String>): List<String?> {
        val (again, first) = lines.partition { it in redrawn }
        val answers = answered(first, asked) + answered(again, kept)
        return lines.map(answers::get)
    }

    private suspend fun answered(lines: List<String>, by: ShorterLines): Map<String, String?> {
        if (lines.isEmpty()) return emptyMap()
        val spaced = TranslationSegments.isSpaced(to)
        return lines.zip(by.of(lines.map(::engineLine)).map { it?.let { short -> spellings.respell(short, spaced) } })
            .toMap()
    }

    private fun engineLine(line: String) = engineLines[line] ?: line
}
