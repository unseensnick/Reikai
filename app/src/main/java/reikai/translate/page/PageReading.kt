package reikai.translate.page

import ai.onnxruntime.OrtSession
import reikai.translate.page.free.Detection
import reikai.translate.page.image.Raster
import reikai.translate.page.model.PageModel

/**
 * A page's regions, and the detector's mask of where its lettering is, which the erase reads; [recorded] when taken
 * from its read record, its regions lettered with their answers already.
 */
class PageRead(val regions: List<PageRegion>, val core: BooleanArray, val recorded: Boolean = false)

/** Japanese in a reading: kana and the CJK ideographs. A reading with none is art the detector took for text. */
internal val JAPANESE_TEXT = Regex("[぀-ヿ㐀-鿿]")

/**
 * What reads pages with the phone's own models for [PagePipeline], over the sessions of the one step that holds the
 * phone for its batch.
 */
internal interface PageReading {
    suspend fun read(page: Raster): PageRead
}

/**
 * What reads a page with an engine that reads images, the detector having found its lettering in its batch's one step
 * on the phone, so the page's requests wait on no draw; a step of its own goes through a [PhoneStep].
 */
internal interface DetectedReading {
    suspend fun read(page: Raster, found: Detection): PageRead
}

/**
 * Work on the phone's models: [run] holds the phone, so one model and one batch's draw at a time across every run,
 * and closes every session [block] opened when it ends. A read waits on its engine between steps, never inside one,
 * so the next batch's requests are out while another batch draws.
 */
internal interface PhoneStep {
    suspend fun <T> run(block: suspend (session: (PageModel) -> OrtSession) -> T): T
}
