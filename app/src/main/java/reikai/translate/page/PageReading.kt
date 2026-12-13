package reikai.translate.page

import reikai.translate.page.image.Raster

/**
 * A page's regions, and the detector's mask of where its lettering is, which the erase reads; [recorded] when taken
 * from its read record, its regions lettered with their answers already.
 */
class PageRead(val regions: List<PageRegion>, val core: BooleanArray, val recorded: Boolean = false)

/** Japanese in a reading: kana and the CJK ideographs. A reading with none is art the detector took for text. */
internal val JAPANESE_TEXT = Regex("[぀-ヿ㐀-鿿]")

/**
 * What reads pages for [PagePipeline], for one batch over the sessions it opens and closes: the phone's own models,
 * or an engine that reads images.
 */
internal interface PageReading {
    suspend fun read(page: Raster): PageRead
}
