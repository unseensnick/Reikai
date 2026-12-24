package reikai.translate.page

import reikai.translate.engine.TranslationFailure
import reikai.translate.page.free.Detection
import reikai.translate.page.image.Raster
import java.lang.Character.UnicodeScript

/**
 * A page's regions, and the detector's mask of where its lettering is, which the erase reads; [recorded] when taken
 * from its read record, its regions lettered with their answers already. One [cutOff] in a second reading (the network,
 * a limit) is its first reading's: lettered and shown, its record never kept, so it is read again. [refused] is why the
 * engine left text of it unanswered, where it said. [bands] holds the masks of its seams' bands kept no record of, by
 * the record each has none of.
 */
class PageRead(
    val regions: List<PageRegion>,
    val core: BooleanArray,
    val recorded: Boolean = false,
    val cutOff: TranslationFailure? = null,
    val bands: Map<String, BooleanArray> = emptyMap(),
    val refused: TranslationFailure? = null,
)

/**
 * Whether a reading holds Japanese lettering, kana, CJK ideographs or the kana marks alone (a scream drawn as ーー), as
 * the glyphs [MissedText.glyphsOf] counts; one with none is art the detector took for text.
 */
internal fun hasJapanese(text: String) =
    text.codePoints().anyMatch { MissedText.isGlyph(it) && UnicodeScript.of(it) != UnicodeScript.HANGUL }

/**
 * What reads pages with the phone's own models for [PagePipeline], over the sessions of the one step that holds the
 * phone for its batch.
 */
internal interface PageReading {
    suspend fun read(page: Raster): PageRead
}

/**
 * What reads a page with an engine that reads images, the detector having found its lettering in its batch's one step
 * on the phone, so the page's requests wait on no draw. It takes no step of its own: only [PagePipeline] holds the
 * phone, a step per batch, so a model is never loaded per page.
 */
internal interface DetectedReading {
    suspend fun read(page: Raster, found: Detection): Checking
}

/**
 * A page its engine has [read], its check still to come: [vote], in the one step on the phone that votes the whole
 * batch once every page of it is asked, then [checked], the engine reading again what the votes doubt. Split so the
 * model never idles behind a draw, and still answers one request at a time. Each step is handed the [Raster] the read
 * saw, so a strip's tiles are not held through the batch.
 */
internal interface Checking {
    val read: PageRead

    /** Whether [vote] has anything to vote on, so a batch with nothing to check takes no step for it. */
    val votes: Boolean

    /** Votes on [raster] by [check], the batch's one Check readings, opened at its first call, null if it will not. */
    fun vote(raster: Raster, check: () -> ReadingCheck?)

    suspend fun checked(raster: Raster): PageRead

    companion object {
        /** A read with nothing to check. */
        fun done(read: PageRead) = object : Checking {
            override val read = read

            override val votes = false

            override fun vote(raster: Raster, check: () -> ReadingCheck?) = Unit

            override suspend fun checked(raster: Raster) = read
        }
    }
}
