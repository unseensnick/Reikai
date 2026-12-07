package reikai.translate.page

import reikai.translate.page.image.Raster

/** A page's regions, and the detector's mask of where its lettering is, which the erase reads. */
class PageRead(val regions: List<PageRegion>, val core: BooleanArray)

/** What reads pages for [PagePipeline], open for one batch: the phone's own models, or an engine that reads images. */
internal interface PageReading : AutoCloseable {
    suspend fun read(page: Raster): PageRead
}
