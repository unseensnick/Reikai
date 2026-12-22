package reikai.translate.page

import ai.onnxruntime.OrtSession
import reikai.translate.TargetScripts
import reikai.translate.page.free.Detection
import reikai.translate.page.image.Raster
import reikai.translate.page.model.PageModel
import java.lang.Character.UnicodeScript

/**
 * A page's regions, and the detector's mask of where its lettering is, which the erase reads; [recorded] when taken
 * from its read record, its regions lettered with their answers already.
 */
class PageRead(val regions: List<PageRegion>, val core: BooleanArray, val recorded: Boolean = false)

/** Whether a reading holds Japanese, kana or CJK ideographs; one with none is art the detector took for text. */
internal fun hasJapanese(text: String) = TargetScripts.originalsOf(text).any { it != UnicodeScript.HANGUL }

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
    suspend fun read(page: Raster, found: Detection): Checking
}

/**
 * A page its engine has [read], its check still to come: [vote] on the phone, which may wait for a draw while the
 * batch's later pages are asked, then [checked], the engine reading again what the votes doubt. Split so the model
 * never idles behind a draw, and still answers one request at a time. Each step is handed the [Raster] the read saw,
 * so a strip's tiles are not held through the batch.
 */
internal interface Checking {
    val read: PageRead

    suspend fun vote(raster: Raster)

    suspend fun checked(raster: Raster): PageRead

    companion object {
        /** A read with nothing to check. */
        fun done(read: PageRead) = object : Checking {
            override val read = read

            override suspend fun vote(raster: Raster) = Unit

            override suspend fun checked(raster: Raster) = read
        }
    }
}

/**
 * Work on the phone's models: [run] holds the phone, so one model and one batch's draw at a time across every run,
 * and closes every session [block] opened when it ends. A read waits on its engine between steps, never inside one,
 * so the next batch's requests are out while another batch draws.
 */
internal interface PhoneStep {
    suspend fun <T> run(block: suspend (session: (PageModel) -> OrtSession) -> T): T
}
