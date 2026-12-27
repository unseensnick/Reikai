package reikai.translate.page

import eu.kanade.tachiyomi.util.lang.Hash
import reikai.domain.translate.NameSpellings
import reikai.translate.respell

/**
 * A page's text as it is drawn in a merged series: each region's English in the series' spelling of the names its own
 * original holds, so a strip's two pages spell the text across their seam alike. The page's record keeps the engine's.
 */
internal fun NameSpellings.spelled(regions: List<PageRegion>, to: String): List<PageRegion> =
    if (isEmpty) regions else regions.map { spelled(it, to) }

internal fun NameSpellings.spelled(region: PageRegion, to: String): PageRegion =
    region.copy(lettering = respell(region.lettering, region.original, to, isPage = true))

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

/** The key [keyOf] made [key] from, itself where it is in no other spelling. */
internal fun plainKeyOf(key: String) = key.replace(suffix, "")

private const val SPELLED = "-"
private const val SPELLED_LENGTH = 8
private val suffix = Regex("$SPELLED[0-9a-f]{$SPELLED_LENGTH}$")
