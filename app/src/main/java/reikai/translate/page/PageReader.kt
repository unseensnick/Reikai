package reikai.translate.page

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import reikai.translate.engine.AiEngine
import reikai.translate.engine.BoxStyle
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.stringOrNull
import reikai.translate.page.image.Box
import reikai.translate.page.image.TextBlocks
import kotlin.math.max
import kotlin.math.min

/** A rectangle as fractions of a page's width and height, so it holds at any resolution the page is decoded at. */
@Serializable
data class PageBox(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    /** This box in the pixels of a [width] by [height] page. */
    fun inPixels(width: Int, height: Int) =
        Box((left * width).toInt(), (top * height).toInt(), (right * width).toInt(), (bottom * height).toInt())
}

/** This pixel box as fractions of a [width] by [height] page. */
fun Box.onPage(width: Int, height: Int) =
    PageBox(left.toFloat() / width, top.toFloat() / height, right.toFloat() / width, bottom.toFloat() / height)

/**
 * One region of lettering on a page: where the original text is ([box]), what it says, what to letter there (its
 * translation, or the English already over it), and where all its lettering is, the original and any English over it
 * ([letterBox], from the close-up read). [drawing] marks lettering drawn into the scene (a sign, a logo), which
 * stays as drawn with its English in a note beside it; false is left out of a read record, so an older record reads
 * as before.
 */
@Serializable
data class PageRegion(
    val box: PageBox,
    val original: String,
    val lettering: String,
    val letterBox: PageBox?,
    val drawing: Boolean = false,
)

/** A JPEG of the page, whole or a part, and the size it was encoded at, which pixel boxes are given in. */
class EncodedImage(val jpeg: ByteArray, val width: Int, val height: Int)

/** The page a reader looks at, kept apart from Android's bitmap so the reader's rules run on the JVM. */
interface PageImage {
    val width: Int
    val height: Int

    /** The whole page, scaled so its long side is at most [maxSide] and its area at most [maxPixels]. */
    fun whole(maxSide: Int, maxPixels: Int): EncodedImage

    /**
     * A part of the page at full resolution, in its pixels, scaled so its long side is [longSide], with [outlines]
     * (page pixels) drawn on it before it is scaled: the first in red, the next in blue.
     */
    fun part(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        longSide: Int,
        outlines: List<Box> = emptyList(),
    ): EncodedImage
}

/** The text detector's lines on a page, in its pixels. */
fun interface PageTextLines {
    suspend fun of(page: PageImage): List<Box>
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
 * On a raw page the detector's text no region touches is read again first ([MissedText]).
 */
class PageReader(private val engine: ReadsImages, private val textLines: PageTextLines) {

    /**
     * [page]'s regions, the page in [from] (the series' language, Japanese when unknown); on a raw page it builds
     * several page-sized masks, so it runs off the main thread.
     */
    suspend fun read(page: PageImage, mode: PageMode, from: String, targetLanguage: String): List<PageRegion> {
        val sent = page.whole(WHOLE_SIDE, WHOLE_PIXELS)
        val ask =
            suspend {
                AiEngine.answerObject(
                    engine.askAboutImage(sent.jpeg, wholePrompt(mode, targetLanguage, sent)),
                    regionList,
                )
            }
        // A model sampling its answer can garble one; asked again, it usually answers whole
        val answer = try {
            ask()
        } catch (_: IllegalArgumentException) {
            ask()
        }
        val lines = textLines.of(page)
        val read = (answer["regions"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.region(sent, mode) }
        // Before anything is asked about them, so a region the model invented costs no close-up; only where a real
        // region's original is in the scripts a cleaned or raw page letters over, or a Latin page would lose its own
        val regions = if (mode == PageMode.OVERLAID || MissedText.isWrittenInOriginal(from)) {
            MissedText.withoutInvented(read, lines, page.width, page.height)
        } else {
            read
        }
        val found = if (mode == PageMode.RAW) {
            val joined = readJoined(page, lines, regions, targetLanguage)
            // Again after: text the whole read left out is read a block at a time, and a caption's lines can be blocks
            val missed = MissedText.withoutRepeated(
                readJoined(page, lines, withMissed(page, joined, lines, targetLanguage), targetLanguage),
                page.width,
                page.height,
            )
            val margin = 2 * TextBlocks.glyphOf(lines)
            // A region still without English is read once more alone; what is left unanswered after is the caller's
            missed.mapNotNull {
                when {
                    MissedText.isStray(it, missed, lines, page.width, page.height) ->
                        stray(page, it, margin, targetLanguage)
                    MissedText.unanswered(it) -> reread(page, it, margin, targetLanguage)
                    else -> it
                }
            }
        } else {
            regions
        }
        val raw = mode == PageMode.RAW
        val kept = if (raw) withoutMarks(page, found, 2 * TextBlocks.glyphOf(lines), targetLanguage) else found
        val boxed = kept.map { if (it.lettering.isBlank()) it else closeUp(page, it, mode) }
        return if (mode == PageMode.OVERLAID) withSideNotes(page, boxed) else withDrawn(page, boxed, lines)
    }

    /**
     * [regions] with the lettering drawn into the scene marked: a region of at least [DRAWN_CHARACTERS] characters
     * whose lines are [DRAWN_GLYPH] times the page's is asked about alone, boxed in a crop. Shorter ones are sound
     * effects and stray strokes far more often than signs, so they go as any other region.
     */
    private suspend fun withDrawn(page: PageImage, regions: List<PageRegion>, lines: List<Box>): List<PageRegion> {
        val w = page.width
        val h = page.height
        val pageGlyph = TextBlocks.glyphOf(lines)
        return regions.map { region ->
            if (region.lettering.isBlank() || characters(region.original) < DRAWN_CHARACTERS) return@map region
            val box = region.box.inPixels(w, h)
            val own = lines.filter { (it.left + it.right) / 2 in box.left..box.right }
                .filter { (it.top + it.bottom) / 2 in box.top..box.bottom }
            if (own.isEmpty() || TextBlocks.glyphOf(own) < DRAWN_GLYPH * pageGlyph) return@map region
            val mx = (box.width * DRAWN_REACH).toInt() + DRAWN_MARGIN
            val my = (box.height * DRAWN_REACH).toInt() + DRAWN_MARGIN
            val crop = page.part(
                max(0, box.left - mx),
                max(0, box.top - my),
                min(w, box.right + mx),
                min(h, box.bottom + my),
                CROP_SIDE,
                outlines = listOf(box),
            )
            val asked = engine.askAboutImage(crop.jpeg, DRAWN_PROMPT) { drawnIn(it) != null }
            if (drawnIn(asked) == true) region.copy(drawing = true) else region
        }
    }

    private fun drawnIn(asked: String): Boolean? = try {
        (AiEngine.answerObject(asked)["drawing"] as? JsonPrimitive)?.booleanOrNull
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun characters(text: String) = text.codePoints().filter(Character::isLetterOrDigit).count()

    /**
     * [regions] of an overlaid page with the notes beside them read apart: a model reading the page whole folds a
     * note written next to a bubble into that bubble's English, so the note keeps its original and is lettered in
     * the bubble too. Each block of the detector's no region's lettering covers is read with its nearest region,
     * both boxed; one with original characters and English becomes its own region, and the region keeps its own.
     */
    private suspend fun withSideNotes(page: PageImage, regions: List<PageRegion>): List<PageRegion> {
        val w = page.width
        val h = page.height
        val found = MissedText.findBeside(textLines.of(page), regions, w, h)
        val read = regions.toMutableList()
        val added = mutableListOf<PageRegion>()
        val margin = 2 * found.glyph
        for (block in found.blocks) {
            // Only text a region may have swallowed: one far from every region was never read into one
            val near = MissedText.nearest(block, read, w, h) ?: continue
            val boxes = listOf(block, read[near].box.inPixels(w, h))
            val crop = page.part(
                max(0, boxes.minOf { it.left } - margin),
                max(0, boxes.minOf { it.top } - margin),
                min(w, boxes.maxOf { it.right } + margin),
                min(h, boxes.maxOf { it.bottom } + margin),
                CROP_SIDE,
                outlines = boxes,
            )
            val answer = try {
                AiEngine.answerObject(engine.askAboutImage(crop.jpeg, SIDE_NOTE_PROMPT))
            } catch (_: IllegalArgumentException) {
                continue
            }
            val red = answer["red"] as? JsonObject ?: continue
            val english = red.text("english")
            // English with no original under it is already clean: an English-only bubble beside a region stays
            if (!red.flag("original") || english.isBlank()) continue
            val own = (answer["blue"] as? JsonObject)?.text("english").orEmpty()
            if (own.isNotBlank()) read[near] = read[near].copy(lettering = own)
            added += PageRegion(block.onPage(w, h), original = "", lettering = english, letterBox = block.onPage(w, h))
        }
        return read + added
    }

    /**
     * [regions] with a caption read a line or two at a time joined ([LineRegions]), and each caption so joined read
     * again whole in one crop: its parts' English, read apart, can repeat a sentence or break off mid-way, and pasted
     * together it would be lettered so. An answer that cannot be used keeps the parts' English. A region over several
     * blocks is split, and each block whose lines it could not hand out is read alone.
     */
    private suspend fun readJoined(
        page: PageImage,
        lines: List<Box>,
        regions: List<PageRegion>,
        target: String,
    ): List<PageRegion> {
        val margin = 2 * TextBlocks.glyphOf(lines)
        // A block split off with no text that the re-read finds none in goes; the missed-text pass tries it again
        return LineRegions.joined(lines, regions, page.width, page.height).mapNotNull { region ->
            if (region in regions) {
                region
            } else {
                // A crop read of a joined caption that leaves most of its parts' text out (素直で for 素直で好きなものや)
                // keeps the parts' reading
                val read = reread(page, region, margin, target)
                val partial =
                    MissedText.hasOriginal(region.original) && !MissedText.repeats(region.original, read.original)
                (if (partial) region else read).takeIf { it.lettering.isNotBlank() }
            }
        }
    }

    /** [region] read again alone in a crop [margin] wider, or as it was when the answer cannot be used. */
    private suspend fun reread(page: PageImage, region: PageRegion, margin: Int, target: String): PageRegion {
        // A region with original text that comes back unanswered is asked again on Retry, not replayed; one with none
        // may rightly read as nothing, and is not paid for again
        val needsAnswer = MissedText.hasOriginal(region.original)
        val asked = askAlone(page, region, margin, target) { !needsAnswer || answeredBy(region, it, target) != null }
        return answeredBy(region, asked, target) ?: region
    }

    /**
     * A stray box ([MissedText.isStray]) as its own crop reads it, or null when the crop shows no original text: a
     * piece of a caption boxed over the art reads as nothing, a short line that only repeats by chance reads back.
     * An answer finding text it leaves untranslated is not kept, so Retry asks again, as [reread]'s are.
     */
    private suspend fun stray(page: PageImage, region: PageRegion, margin: Int, target: String): PageRegion? {
        val asked = askAlone(page, region, margin, target) {
            val answer = runCatching { AiEngine.answerObject(it) }.getOrNull()
            answer != null && (answeredBy(region, it, target) != null || !MissedText.hasOriginal(answer.text("text")))
        }
        return answeredBy(region, asked, target)
    }

    /**
     * [regions] without a single stroke-like character (三, ＝) that its crop shows to be drawn marks, speed lines
     * read as a character. Only such characters are asked: a stylised sound effect (ゴシ) can read as drawing too.
     */
    private suspend fun withoutMarks(
        page: PageImage,
        regions: List<PageRegion>,
        margin: Int,
        target: String,
    ): List<PageRegion> = regions.filterNot { region ->
        val chars = region.original.filterNot { it.isWhitespace() || it in MARK_PUNCTUATION }
        chars.length == 1 && chars[0] in STROKE_LIKE &&
            askAlone(page, region, margin, target, DRAWN_MARKS) { drawnMarks(it) != null }.let(::drawnMarks) == true
    }

    // Whether an answer to DRAWN_MARKS says the marks are drawing, or null when it cannot be read
    private fun drawnMarks(asked: String): Boolean? = try {
        (AiEngine.answerObject(asked)["lettering"] as? JsonPrimitive)?.booleanOrNull?.not()
    } catch (_: IllegalArgumentException) {
        null
    }

    /** The answer to [region] asked about alone, boxed in a crop [margin] wider; [usable] decides what is kept. */
    private suspend fun askAlone(
        page: PageImage,
        region: PageRegion,
        margin: Int,
        target: String,
        prompt: String = missedPrompt(false, target),
        usable: (String) -> Boolean,
    ): String {
        val w = page.width
        val h = page.height
        val box = region.box.inPixels(w, h)
        val crop = page.part(
            max(0, box.left - margin),
            max(0, box.top - margin),
            min(w, box.right + margin),
            min(h, box.bottom + margin),
            CROP_SIDE,
            outlines = listOf(box),
        )
        return engine.askAboutImage(crop.jpeg, prompt, usable)
    }

    /** Whether a missed block's [asked] answer can be read and translates any original text it found. */
    private fun answersMissed(asked: String, paired: Boolean): Boolean {
        val answer = try {
            AiEngine.answerObject(asked)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val red = (if (paired) answer["red"] as? JsonObject else answer) ?: return false
        return !MissedText.hasOriginal(red.text("text")) || red.text("translation").isNotBlank()
    }

    /**
     * [region] as a re-read [asked] reads it, or null when the answer cannot be read, leaves it unanswered, or slips
     * original characters into a [target] written in another script (陆续 in an English sentence).
     */
    private fun answeredBy(region: PageRegion, asked: String, target: String): PageRegion? {
        val answer = try {
            AiEngine.answerObject(asked)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return region.copy(original = answer.text("text"), lettering = answer.text("translation"))
            .takeUnless {
                MissedText.unanswered(it) || !MissedText.hasOriginal(it.original) ||
                    (MissedText.hasOriginal(it.lettering) && !MissedText.namesOriginalScript(target))
            }
    }

    /**
     * [regions] with the text the whole read left out, each missed block read in a crop beside its nearest region,
     * both boxed, so a sentence run across two bubbles is split between them.
     */
    private suspend fun withMissed(
        page: PageImage,
        regions: List<PageRegion>,
        lines: List<Box>,
        target: String,
    ): List<PageRegion> {
        val w = page.width
        val h = page.height
        val found = MissedText.find(lines, regions, w, h)
        val read = regions.toMutableList()
        val split = mutableSetOf<Int>()
        val added = mutableListOf<PageRegion>()
        val margin = 2 * found.glyph
        for (block in found.blocks) {
            val near = MissedText.nearest(block, read, w, h)
            val boxes = listOfNotNull(block, near?.let { read[it].box.inPixels(w, h) })
            val crop = page.part(
                max(0, boxes.minOf { it.left } - margin),
                max(0, boxes.minOf { it.top } - margin),
                min(w, boxes.maxOf { it.right } + margin),
                min(h, boxes.maxOf { it.bottom } + margin),
                CROP_SIDE,
                outlines = boxes,
            )
            // A request that fails fails the page, as a close-up's does; an answer that cannot be read skips the block,
            // and is asked again on Retry, as is one leaving original text untranslated
            val asked = engine.askAboutImage(crop.jpeg, missedPrompt(near != null, target)) {
                answersMissed(it, paired = near != null)
            }
            val answer = try {
                AiEngine.answerObject(asked)
            } catch (_: IllegalArgumentException) {
                continue
            }
            val red = (if (near == null) answer else answer["red"] as? JsonObject) ?: continue
            val text = red.text("text")
            val translation = red.text("translation")
            // Only text in another script is erased and lettered; a sign in the target's letters or a lone "!" stays
            if (!MissedText.hasOriginal(text) || translation.isBlank()) continue
            val blue = answer["blue"] as? JsonObject
            if (near != null && answer.flag("same_bubble") && answer.text("together").isNotBlank()) {
                // A column the region's box left out of its own bubble: the box grows to it. The lettering stays when
                // the page read had the column's text; a read that left it out lettered part of the bubble
                val region = read[near]
                val grown = region.box.inPixels(w, h).let {
                    Box(
                        min(it.left, block.left),
                        min(it.top, block.top),
                        max(it.right, block.right),
                        max(it.bottom, block.bottom),
                    )
                }
                val readHadIt = MissedText.repeats(text, region.original)
                val lettering = if (readHadIt) region.lettering else answer.text("together")
                read[near] = region.copy(
                    box = grown.onPage(w, h),
                    original = blue?.text("text").orEmpty() + text,
                    lettering = lettering,
                )
                continue
            }
            if (near != null && blue != null && blue.text("translation").isNotBlank()) {
                read[near] = read[near].copy(original = blue.text("text"), lettering = blue.text("translation"))
                split += near
            }
            added += PageRegion(block.onPage(w, h), text, translation, letterBox = null)
        }
        // A split can hand a region the text of a bubble another region already reads, its box having sat between
        // one at a time, so of two that repeat each other the second, its twin gone, stays
        val dropped = mutableSetOf<Int>()
        for (i in split.sorted()) {
            val repeat = read.indices.any {
                it != i && it !in dropped &&
                    MissedText.within(read[i].original, read[it].original)
            }
            if (repeat) dropped += i
        }
        val kept = read.filterIndexed { i, _ -> i !in dropped }
        return kept.map { withoutAdded(page, it, added, lines, margin, target) } + added
    }

    /**
     * [region] read again in a crop around its own detected lines when it holds the text of a block [added] read on
     * its own: boxed off its bubble, it took a neighbour's line too (来ました!! with 救急車到着です!!), and a crop of
     * its box still shows that line. It stays as it was when the crop still holds the line, cannot be used, or its box
     * covers no line of its own.
     */
    private suspend fun withoutAdded(
        page: PageImage,
        region: PageRegion,
        added: List<PageRegion>,
        lines: List<Box>,
        margin: Int,
        target: String,
    ): PageRegion {
        val w = page.width
        val h = page.height
        val box = region.box.inPixels(w, h)
        fun overlaps(a: Box, b: Box) = a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom
        val taken = added.filter { MissedText.within(it.original, region.original) }
        // A block counts as missed with a fifth of it under a box, so a line the box clips may be the added one
        val away = taken.map { it.box.inPixels(w, h) }
        val own = lines.filter { line -> overlaps(line, box) && away.none { overlaps(line, it) } }
        if (taken.isEmpty() || own.isEmpty()) return region
        val read = reread(page, region.copy(box = Box.around(own).onPage(w, h)), margin, target)
        return if (taken.any { MissedText.within(it.original, read.original) }) region else read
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

    private fun JsonObject.flag(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull == true

    private fun JsonObject.text(key: String) = this[key]?.stringOrNull().orEmpty()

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
                    "original text and its translation into $target. $SOUND_EFFECTS"
            // By block, not by place: asked for every place characters show, Qwen3-VL gave a region per word
            PageMode.OVERLAID ->
                "On this manga page English lettering was drawn over the original Japanese text, which was " +
                    "never erased, so in places both overlap. List each separate block of lettering where Japanese, " +
                    "Chinese or Korean characters are still visible, including ones touching the English: a speech " +
                    "bubble, each part of two bubbles joined together, a caption, a sign, or a note written outside " +
                    "a bubble, which is its own block and never part of the bubble's. For each give one box " +
                    "covering the original and the English lettered on it, and all of that block's English, word " +
                    "for word. Do not read or transcribe the original."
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

    private fun missedPrompt(paired: Boolean, target: String) = if (paired) {
        "This crop from a manga page has a red box and a blue box. Read the Japanese, Chinese or Korean text inside " +
            "each box only. The two may be one sentence split across two speech bubbles: then give each box the " +
            "translation into $target of its own part only, so that read in order the two parts make the " +
            "sentence. If the red box holds no such text (only Latin letters, or a drawing), give it empty " +
            "strings. Set same_bubble to true when both boxes sit inside one speech bubble, and then give together " +
            "the translation of all of that bubble's text read in order. $SOUND_EFFECTS Reply with only JSON: " +
            "{\"red\": {\"text\": \"...\", \"translation\": \"...\"}, \"blue\": {\"text\": \"...\", " +
            "\"translation\": \"...\"}, \"same_bubble\": false, \"together\": \"...\"}."
    } else {
        "Read the Japanese, Chinese or Korean text inside the red box of this manga crop and translate it into " +
            "$target. If it holds no such text, give empty strings. $SOUND_EFFECTS Reply with only JSON: " +
            "{\"text\": \"...\", \"translation\": \"...\"}."
    }

    companion object {
        // Claude scales a larger image down to these, so the pixels it answers in are the ones sent
        private const val WHOLE_SIDE = 1568
        private const val WHOLE_PIXELS = 1_150_000
        private const val CROP_SIDE = 1000
        private const val STROKE_LIKE = "一二三ー－―＝=川ノ彡ミ｜|〃"
        private const val MARK_PUNCTUATION = "!！?？…。、・"
        private const val DRAWN_MARKS = "Look at the marks inside the red box of this manga crop. Are they written " +
            "lettering (characters a reader reads, including a sound effect), or part of the drawing (speed lines, " +
            "motion or emphasis strokes, effect marks) that only look like a character? Reply with only JSON: " +
            "{\"lettering\": true or false}."

        // Asked for a translation alone, models explain a sound effect in brackets: "Roar (sound of airplane)"
        // Asked for "the sound itself", a model spelled the Japanese in Latin letters ("Kuse-shi!" for an insult)
        private val regionList = AiEngine.BareList("regions") { it is JsonObject }

        internal const val SOUND_EFFECTS =
            "Translate a sound effect or an exclamation into an English one, never Japanese spelled in Latin " +
                "letters, and give one translation, with no alternatives and no explanation in brackets."

        // Measured on 64 crops from four sources: every sign was 3 characters or more, every false answer 2 or fewer
        private const val DRAWN_CHARACTERS = 3
        private const val DRAWN_GLYPH = 1.4
        private const val DRAWN_REACH = 0.75
        private const val DRAWN_MARGIN = 40

        private const val DRAWN_PROMPT = "This crop is from a manga page. Is the lettering inside the red box " +
            "part of the drawing itself, such as a title, a logo, a sign, a poster or a label in the scene? Answer " +
            "false for a sound effect, a shout, speech or a narration caption. Reply with only JSON: " +
            "{\"drawing\": true or false}."

        private const val SIDE_NOTE_PROMPT = "This crop from a manga page has English lettering drawn over the " +
            "original text, which was never erased. It has a red box and a blue box. For each box give the English " +
            "lettered inside that box only, word for word, or an empty string if there is none, and whether any " +
            "Japanese, Chinese or Korean characters are visible inside the red box. Reply with only JSON: " +
            "{\"red\": {\"english\": \"...\", \"original\": true or false}, \"blue\": {\"english\": \"...\"}}."
    }
}
