package reikai.translate.page

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import reikai.novel.translate.engine.AiEngine
import reikai.novel.translate.engine.BoxStyle
import reikai.novel.translate.engine.ReadsImages
import kotlin.math.max
import kotlin.math.min

/** A rectangle as fractions of a page's width and height, so it holds at any resolution the page is decoded at. */
data class PageBox(val left: Float, val top: Float, val right: Float, val bottom: Float)

/**
 * One region of lettering on a page: where the original text is ([box]), what it says, what to letter there (its
 * translation, or the English already over it), and where all its lettering is, the original and any English over it
 * ([letterBox], from the close-up read).
 */
data class PageRegion(val box: PageBox, val original: String, val lettering: String, val letterBox: PageBox?)

/** A JPEG of the page, whole or a part, and the size it was encoded at, which pixel boxes are given in. */
class EncodedImage(val jpeg: ByteArray, val width: Int, val height: Int)

/** The page a reader looks at, kept apart from Android's bitmap so the reader's rules run on the JVM. */
interface PageImage {
    val width: Int
    val height: Int

    /** The whole page, scaled so its long side is at most [maxSide] and its area at most [maxPixels]. */
    fun whole(maxSide: Int, maxPixels: Int): EncodedImage

    /** A part of the page at full resolution, in its pixels, scaled so its long side is [longSide]. */
    fun part(left: Int, top: Int, right: Int, bottom: Int, longSide: Int): EncodedImage
}

enum class PageMode {
    /** A page in its original language, to translate. */
    RAW,

    /** A scanlated page whose English was lettered over the original text without erasing it. */
    OVERLAID,
}

/**
 * Reads a manga page with an engine that looks at images: one read of the whole page lists its lettering, then a
 * close-up of each region boxes all its lettering, since the whole page shrunk to the model's size blurs tangled
 * lettering. The lettering stays the first read's, since on a degraded crop the close-up can invent a sentence.
 */
class PageReader(private val engine: ReadsImages) {

    suspend fun read(page: PageImage, mode: PageMode, targetLanguage: String): List<PageRegion> {
        val sent = page.whole(WHOLE_SIDE, WHOLE_PIXELS)
        val answer = AiEngine.answerObject(engine.askAboutImage(sent.jpeg, wholePrompt(mode, targetLanguage, sent)))
        val regions = (answer["regions"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.region(sent, mode) }
        return regions.map { if (it.lettering.isBlank()) it else closeUp(page, it, mode) }
    }

    private suspend fun closeUp(page: PageImage, region: PageRegion, mode: PageMode): PageRegion {
        val w = page.width
        val h = page.height
        val x0 = region.box.left * w
        val y0 = region.box.top * h
        val x1 = region.box.right * w
        val y1 = region.box.bottom * h
        // generous sideways: a scanlator's English often runs well past the original column
        val px = 0.6f * (x1 - x0) + 20
        val py = 0.25f * (y1 - y0) + 20
        val cx0 = max(0f, x0 - px).toInt()
        val cy0 = max(0f, y0 - py).toInt()
        val cx1 = min(w.toFloat(), x1 + px).toInt()
        val cy1 = min(h.toFloat(), y1 + py).toInt()
        if (cx1 <= cx0 || cy1 <= cy0) return region
        val crop = page.part(cx0, cy0, cx1, cy1, CROP_SIDE)
        val text = engine.askAboutImage(crop.jpeg, closeUpPrompt(crop, mode))
        // an unreadable answer costs only the lettering's own box, since the first read's box still serves; a failed
        // request (a key refused, a rate limit) fails the page, as the next region's would fail too
        val inCrop = try {
            AiEngine.answerObject(text).boxIn(crop)
        } catch (_: IllegalArgumentException) {
            null
        } ?: return region
        val cw = (cx1 - cx0).toFloat()
        val ch = (cy1 - cy0).toFloat()
        return region.copy(
            letterBox = PageBox(
                (cx0 + inCrop.left * cw) / w,
                (cy0 + inCrop.top * ch) / h,
                (cx0 + inCrop.right * cw) / w,
                (cy0 + inCrop.bottom * ch) / h,
            ),
        )
    }

    private fun JsonObject.region(image: EncodedImage, mode: PageMode): PageRegion? {
        val box = boxIn(image) ?: return null
        return PageRegion(box, text("text"), text(letteringKey(mode)), letterBox = null)
    }

    private fun letteringKey(mode: PageMode) = when (mode) {
        PageMode.RAW -> "translation"
        PageMode.OVERLAID -> "english"
    }

    /** The answer's box as fractions of [image], read in the convention the engine's model was asked for. */
    private fun JsonObject.boxIn(image: EncodedImage): PageBox? {
        val v = ((this["box_2d"] ?: this["box"]) as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull?.toFloat() }
            ?.takeIf { it.size == 4 } ?: return null
        val box = when (engine.boxes) {
            BoxStyle.PIXELS -> PageBox(v[0] / image.width, v[1] / image.height, v[2] / image.width, v[3] / image.height)
            BoxStyle.YX_1000 -> PageBox(v[1] / 1000, v[0] / 1000, v[3] / 1000, v[2] / 1000)
            BoxStyle.XY_1000 -> PageBox(v[0] / 1000, v[1] / 1000, v[2] / 1000, v[3] / 1000)
        }
        val clamped = PageBox(
            box.left.coerceIn(0f, 1f),
            box.top.coerceIn(0f, 1f),
            box.right.coerceIn(0f, 1f),
            box.bottom.coerceIn(0f, 1f),
        )
        return clamped.takeIf { it.right > it.left && it.bottom > it.top }
    }

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

    private fun boxShape(image: EncodedImage) = when (engine.boxes) {
        BoxStyle.PIXELS -> "\"box\": [x0, y0, x1, y1]" to "box in pixels of this ${image.width}x${image.height} image"
        BoxStyle.YX_1000 ->
            "\"box_2d\": [ymin, xmin, ymax, xmax]" to "box_2d in 0-1000 coordinates of the image, y first"
        BoxStyle.XY_1000 -> "\"box\": [x0, y0, x1, y1]" to "box in 0-1000 coordinates of the image width and height"
    }

    private fun wholePrompt(mode: PageMode, target: String, image: EncodedImage): String {
        val (shape, unit) = boxShape(image)
        val ask = when (mode) {
            PageMode.RAW ->
                "List every text region on this manga page (speech bubbles, captions, sound effects), with its " +
                    "original text and its translation into $target."
            PageMode.OVERLAID ->
                "On this manga page English lettering was drawn over the original Japanese text, which was " +
                    "never erased, so in places both overlap. List every place where Japanese, Chinese or Korean " +
                    "characters are visible, including the ones touching English. For each give one box covering " +
                    "the original and the English lettered on it, and the English already lettered there, word for " +
                    "word. Do not read or transcribe the original."
        }
        val lettering = when (mode) {
            PageMode.RAW -> "\"translation\": its translation into $target"
            PageMode.OVERLAID -> "\"english\": the English lettered there"
        }
        return "$ask Reply with only JSON: {\"regions\": [{$shape, \"text\": original text, $lettering}]}, $unit."
    }

    private fun closeUpPrompt(image: EncodedImage, mode: PageMode): String {
        val (shape, unit) = boxShape(image)
        return when (mode) {
            PageMode.RAW ->
                "This crop is from a manga page. Give one box around all the lettering near the centre of the crop, " +
                    "including any outline around the letters. Reply with only JSON: {$shape} with $unit."
            // asked to transcribe too, since naming the words keeps the box on the right lettering
            PageMode.OVERLAID ->
                "This crop from a manga page has English lettering drawn over or beside the original text. " +
                    "Transcribe the English that belongs with the text near the centre of the crop, word for word, " +
                    "choosing the reading that fits the sentence where a word is unclear. Also give one box around " +
                    "all of that lettering, the original and the English together, including any outline around the " +
                    "letters. Reply with only JSON: {\"english\": \"...\", $shape} with $unit."
        }
    }

    companion object {
        // Claude scales a larger image down to these, so the pixels it answers in are the ones sent
        private const val WHOLE_SIDE = 1568
        private const val WHOLE_PIXELS = 1_150_000
        private const val CROP_SIDE = 1000
    }
}
