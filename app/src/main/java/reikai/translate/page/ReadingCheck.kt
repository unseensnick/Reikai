package reikai.translate.page

import ai.onnxruntime.OrtSession
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import logcat.LogPriority
import logcat.logcat
import reikai.translate.engine.AiEngine
import reikai.translate.engine.ReadsImages
import reikai.translate.page.free.MangaOcr
import reikai.translate.page.free.TextRecogniser
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.image.TextBlock
import reikai.translate.page.model.PageModel
import java.io.File

/**
 * Check readings: an image-reading engine's transcription of a region set against the phone's two recognisers
 * ([ReadingVote]), or Korean against its own one, and a region they doubt read again by the engine from a close crop,
 * told nothing of what they read. Open for one page's votes, about 155 MB held until its step ends.
 */
internal class ReadingCheck(
    private val recogniser: TextRecogniser,
    private val mangaOcr: MangaOcr,
    /** Null where its files are not on the phone yet, as for a download that predates it: Korean goes unchecked. */
    private val korean: TextRecogniser?,
) {

    /**
     * The vote on the lettering in [box] of [page], read along the detector's [lines]: how many characters of a
     * reading of it the recognisers read another way, by [ReadingVote.alone] where [first], the reading checked, is
     * Korean, else both.
     */
    fun vote(page: Raster, gray: IntArray, lines: List<Box>, box: Box, first: String): (String) -> Int {
        val mine = linesIn(lines, box)
        if (HANGUL.containsMatchIn(first)) {
            val heard = korean?.read(page, mine) ?: return { 0 }
            return { reading -> ReadingVote.alone(reading, heard, first) }
        }
        val recognised = recogniser.read(page, mine)
        val read = if (mine.isEmpty()) {
            mangaOcr.read(gray, page.width, box.grown(MARGIN, within = page.bounds))
        } else {
            TextBlock(box, mine).crops(page.width, page.height).joinToString("") { mangaOcr.read(gray, page.width, it) }
        }
        return { reading -> ReadingVote.suspects(reading, recognised, read).size }
    }

    companion object {
        // The detector's lines a box holds: those whose middle lies within it, give or take this many pixels
        private const val MARGIN = 8

        private val HANGUL = Regex("[가-힯]")

        // As the spike read a doubted region again: a quarter of each side around it, at 800 px, with no box drawn
        private const val CLOSE_PAD = 10
        private const val CLOSE_SIDE = 800

        // The page's own script, as a Chinese or Korean page's text is checked too
        const val TRANSCRIBE = "Transcribe the Japanese, Chinese or Korean text in the middle of this manga crop " +
            "exactly, character by character, small kana and long vowel marks included. Reply with the text only."

        /** The user's own [instructions] as a question that translates is told them; nothing for none. */
        fun guided(instructions: String) = if (instructions.isBlank()) "" else GUIDED + instructions + "\n"

        private const val GUIDED =
            "\nFollow the reader's own instructions for the translations, as far as they fit the answer asked for below:\n"

        fun retranslate(target: String, terms: List<Pair<String, String>>, instructions: String = "") =
            "Transcribe the Japanese, Chinese " +
                "or Korean text in the middle of this manga crop exactly, character by character, small kana and " +
                "long vowel marks included, then translate it into $target, keeping every name and form of address. " +
                "${PageReader.soundEffects(
                    target,
                )}${guided(instructions)} Reply with only a JSON object, with no other text: " +
                "{\"original\": \"...\", \"translation\": \"...\"}." +
                AiEngine.spellings(terms)

        /**
         * The check when [checks], or null when it is off or its files will not open, which never stops a page. An
         * Error (out of memory) goes on: the page would only meet it again.
         */
        fun openIf(checks: Boolean, session: (PageModel) -> OrtSession, fileOf: (PageModel) -> File): ReadingCheck? {
            if (!checks) return null
            return try {
                open(session, fileOf)
            } catch (e: Exception) {
                logcat(LogPriority.WARN) { "Check readings could not open: ${e.javaClass.simpleName}" }
                null
            }
        }

        // Counts only: a page's text never goes in the log
        fun logged(checked: Int, doubted: Int) =
            logcat(LogPriority.INFO) { "Check readings: $doubted of $checked regions read again" }

        /** The check over sessions [session] opens and the files [fileOf] gives. */
        fun open(session: (PageModel) -> OrtSession, fileOf: (PageModel) -> File) = ReadingCheck(
            TextRecogniser(
                session(PageModel.TEXT_RECOGNISER),
                fileOf(PageModel.TEXT_RECOGNISER_CHARACTERS).readLines(),
            ),
            MangaOcr.open(session, fileOf),
            try {
                TextRecogniser(
                    session(PageModel.KOREAN_RECOGNISER),
                    fileOf(PageModel.KOREAN_RECOGNISER_CHARACTERS).readLines(),
                )
            } catch (e: Exception) {
                logcat(LogPriority.WARN) { "Check readings has no Korean recogniser: ${e.javaClass.simpleName}" }
                null
            },
        )

        /** The lines of [lines] whose middle lies in [box], give or take [MARGIN]. */
        fun linesIn(lines: List<Box>, box: Box): List<Box> = lines.filter {
            (it.left + it.right) / 2 in box.left - MARGIN..box.right + MARGIN &&
                (it.top + it.bottom) / 2 in box.top - MARGIN..box.bottom + MARGIN
        }

        /** [box] of [image] with a quarter of its width and height around it, at the size the spike read again at. */
        fun closeCrop(image: PageImage, box: Box): EncodedImage {
            val padX = box.width / 4 + CLOSE_PAD
            val padY = box.height / 4 + CLOSE_PAD
            val (left, top, right, bottom) = box.grown(padX, padY, image.bounds)
            return image.part(left, top, right, bottom, CLOSE_SIDE)
        }

        /**
         * [regions] of a [width] by [height] page with each translated one whose original the [vote] doubts read
         * [again], the original and English both replaced when the re-read is [better]; else it keeps its first.
         */
        suspend fun checkedRegions(
            regions: List<PageRegion>,
            width: Int,
            height: Int,
            vote: (Box) -> (String) -> Int,
            again: suspend (Box) -> Pair<String, String>?,
        ): List<PageRegion> {
            val checked = regions.filter(::isChecked)
            var doubted = 0
            return regions.map { region ->
                val box = region.box.inPixels(width, height)
                if (region !in checked) return@map region
                val suspects = vote(box)
                if (suspects(region.original) == 0) return@map region
                doubted++
                val (original, english) = again(box) ?: return@map region
                if (!better(original, region.original, suspects)) return@map region
                region.copy(original = original, lettering = english)
            }.also { logged(checked.size, doubted) }
        }

        /** Whether [region] is one [checkedRegions] has the vote on: translated, its original in an original script. */
        fun isChecked(region: PageRegion) = region.lettering.isNotBlank() && MissedText.hasOriginal(region.original)

        /**
         * Whether the vote, as [suspects], doubts the re-read [again] less than [first]: a re-read can misread too. One
         * shorter than [first] by more than the vote's own gap is not, since the vote never counts what a reading lacks.
         */
        fun better(again: String, first: String, suspects: (String) -> Int) =
            ReadingVote.normalized(again).size >= ReadingVote.normalized(first).size - ReadingVote.MAX_INNER_GAP &&
                suspects(again) < suspects(first)

        /** The engine's second transcription of [box], or null when it reads no original text there or fails. */
        suspend fun transcribe(engine: ReadsImages, image: PageImage, box: Box): String? = orNull {
            MissedText.oneLine(engine.askAboutImage(closeCrop(image, box).jpeg, TRANSCRIBE))
                .takeIf { MissedText.hasOriginal(it) }
        }

        /** The engine's second transcription of [box] with its translation into [target], or null as [transcribe]. */
        suspend fun retranslate(
            engine: ReadsImages,
            image: PageImage,
            box: Box,
            target: String,
            terms: List<Pair<String, String>>,
            instructions: String = "",
        ): Pair<String, String>? = orNull {
            val prompt = retranslate(target, terms, instructions)
            val answer =
                AiEngine.answerObject(engine.askAboutImage(closeCrop(image, box).jpeg, prompt, RegionAnswer::readable))
            val original = (answer["original"] as? JsonPrimitive)?.content?.let(MissedText::oneLine)
            val translation = (answer["translation"] as? JsonPrimitive)?.content?.trim()
            if (original == null || !MissedText.hasOriginal(original) || translation.isNullOrBlank()) {
                null
            } else {
                original to translation
            }
        }

        // A re-read is a second opinion, so one that fails keeps the first reading rather than failing the page
        private inline fun <T> orNull(read: () -> T?): T? = try {
            read()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN) { "Check readings' re-read failed: ${e.javaClass.simpleName}" }
            null
        }
    }
}
