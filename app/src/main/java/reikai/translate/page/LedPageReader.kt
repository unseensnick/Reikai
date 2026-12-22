package reikai.translate.page

import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.page.free.Detection
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.image.TextBlock
import reikai.translate.page.image.TextBlocks
import reikai.translate.page.model.PageModel
import java.io.File

/**
 * Reads pages led by the phone's text detector: its lines grouped into blocks as the free reader groups them, and each
 * block read by an engine that reads images from a crop with the block boxed in red, since the crop's margin shows
 * the neighbouring text and an unboxed crop had a model transcribe that too. The regions come back untranslated, for
 * the text engine. A small local model reads a page this way far better than it finds the bubbles itself. The
 * detector runs in its batch's step before any request, so the phone is free while the engine answers.
 */
internal class LedPageReader(
    private val phone: PhoneStep,
    private val fileOf: (PageModel) -> File,
    private val engine: ImageQuestions,
    /** Check readings. */
    private val checks: Boolean,
) : DetectedReading {

    override suspend fun read(page: Raster, found: Detection): Checking {
        val w = page.width
        val h = page.height
        val blocks = TextBlocks.of(page.gray(), found.lines, found.bubbles, w, h)
        val image = RasterPageImage(page)
        // A drawing or English the detector took for text reads as nothing, or as no original script
        val texts = blocks.mapNotNull { block ->
            // The prompt answers nothing where the box holds no such text, so a reply that is neither (a refusal, English
            // or a drawing read out) is not kept and is asked once more, to a free engine, then read as nothing. A block no
            // reply came back for at all (cut off at the cap) fails the page, so Retry asks it rather than leave it out
            val jpeg = crop(image, block.box).jpeg
            var replied = false
            val read = { reply: String ->
                replied = true
                reply.takeIf { it.isBlank() || MissedText.hasOriginal(it) }
            }
            val text = engine.readAboutImage(jpeg, PROMPT, read) ?: engine.readAboutImage(jpeg, PROMPT, read)
            val unread = text == null && !replied
            if (unread) throw TranslationFailure("No reply came back for a block", ErrorCode.BAD_ANSWER)
            if (text != null && MissedText.hasOriginal(text)) block to MissedText.oneLine(text) else null
        }
        val unchecked = regionsOf(texts, null, image, w, h, found.core)
        if (!checks || texts.isEmpty()) return Checking.done(unchecked)
        return object : Checking {
            override val read = unchecked
            private var votes: List<(String) -> Int>? = null

            // Every vote on the phone first, then the re-reads with the phone let go; a vote reads only the page
            override suspend fun vote(raster: Raster) {
                votes = phone.run { session ->
                    ReadingCheck.openIf(checks, session, fileOf)?.let { check ->
                        val gray = raster.gray()
                        texts.map { (block, text) -> check.vote(raster, gray, block.lines, block.box, text) }
                    }
                }
            }

            override suspend fun checked(raster: Raster) =
                regionsOf(texts, votes, RasterPageImage(raster), w, h, unchecked.core)
        }
    }

    private suspend fun regionsOf(
        texts: List<Pair<TextBlock, String>>,
        votes: List<(String) -> Int>?,
        image: PageImage,
        w: Int,
        h: Int,
        core: BooleanArray,
    ): PageRead {
        var doubted = 0
        val regions = texts.mapIndexed { i, (block, text) ->
            val doubting = votes?.get(i)?.takeIf { it(text) > 0 }
            if (doubting != null) doubted++
            val again = doubting?.let { v ->
                ReadingCheck.transcribe(engine, image, block.box)?.takeIf { ReadingCheck.better(it, text, v) }
            }
            PageRegion(block.box.onPage(w, h), original = again ?: text, lettering = "", letterBox = null)
        }
        if (votes != null) ReadingCheck.logged(votes.size, doubted)
        return PageRead(regions, core)
    }

    private fun crop(image: PageImage, box: Box): EncodedImage {
        val pad = box.width.coerceAtLeast(box.height) / 4 + PAD
        val outline = box.grown(OUTLINE_GAP, within = image.bounds)
        val (left, top, right, bottom) = box.grown(pad, within = image.bounds)
        return image.part(left, top, right, bottom, CROP_SIDE, outlines = listOf(outline))
    }

    companion object {
        const val PROMPT = "Transcribe the Japanese, Chinese or Korean text inside the red box of this manga crop " +
            "exactly, and nothing outside it, character by character, small kana and long vowel marks included. " +
            "Reply with the text only, or with nothing if the box holds no such text (only a drawing or English)."

        // As the spike cut them: a quarter of the block's longer side and a little more, read at 768 px
        private const val PAD = 10
        private const val OUTLINE_GAP = 6
        private const val CROP_SIDE = 768
    }
}
