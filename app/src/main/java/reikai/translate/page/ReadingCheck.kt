package reikai.translate.page

import ai.onnxruntime.OrtSession
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import logcat.LogPriority
import logcat.logcat
import reikai.novel.translate.engine.AiEngine
import reikai.novel.translate.engine.ReadsImages
import reikai.translate.page.free.MangaOcr
import reikai.translate.page.free.Onnx
import reikai.translate.page.free.TextRecogniser
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.image.TextBlock
import reikai.translate.page.model.PageModel
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * Check readings: an image-reading engine's transcription of a region set against the phone's two recognisers
 * ([ReadingVote]), and a region they both doubt read again by the engine from a close crop, told nothing of what
 * they read. Open for one batch beside its reader, about 140 MB held until it is closed.
 */
internal class ReadingCheck(
    private val recogniser: TextRecogniser,
    private val mangaOcr: MangaOcr,
    private val sessions: List<OrtSession>,
) : AutoCloseable {

    // ONNX Runtime frees a closed session's memory at once, so a close must never overlap a read still running
    private val lock = Any()
    private var closed = false

    override fun close() = synchronized(lock) {
        closed = true
        sessions.forEach(OrtSession::close)
    }

    /** Whether both recognisers doubt [reading] of the lettering in [box] of [page], read along the detector's [lines]. */
    fun doubts(page: Raster, gray: IntArray, lines: List<Box>, box: Box, reading: String): Boolean =
        synchronized(lock) {
            check(!closed) { "The page models were closed" }
            val mine = linesIn(lines, box)
            val recognised = recogniser.read(page, mine)
            val read = if (mine.isEmpty()) {
                mangaOcr.read(gray, page.width, box.grown(MARGIN, page.width, page.height))
            } else {
                TextBlock(box, mine).crops(page.width, page.height).joinToString("") {
                    mangaOcr.read(gray, page.width, it)
                }
            }
            ReadingVote.doubts(reading, recognised, read)
        }

    companion object {
        // The detector's lines a box holds: those whose middle lies within it, give or take this many pixels
        private const val MARGIN = 8

        // As the spike read a doubted region again: a quarter of each side around it, at 800 px, with no box drawn
        private const val CLOSE_PAD = 10
        private const val CLOSE_SIDE = 800

        const val TRANSCRIBE = "Transcribe the Japanese text in the middle of this manga crop exactly, character by " +
            "character, small kana and long vowel marks included. Reply with the text only."

        fun retranslate(target: String) = "Transcribe the Japanese text in the middle of this manga crop exactly, " +
            "character by character, small kana and long vowel marks included, then translate it into $target. " +
            "Reply with only a JSON object, with no other text: {\"original\": \"...\", \"translation\": \"...\"}."

        /** The check when [checks], or null when it is off or its files will not open, which never stops a page. */
        fun openIf(checks: Boolean, fileOf: (PageModel) -> File): ReadingCheck? = if (checks) {
            runCatching { open(fileOf) }
                .onFailure { logcat(LogPriority.WARN) { "Check readings could not open: ${it.javaClass.simpleName}" } }
                .getOrNull()
        } else {
            null
        }

        // Counts only: a page's text never goes in the log
        fun logged(checked: Int, doubted: Int) =
            logcat(LogPriority.INFO) { "Check readings: $doubted of $checked regions read again" }

        /** The check over the model files [fileOf] gives. */
        fun open(fileOf: (PageModel) -> File): ReadingCheck = Onnx.opening { open, opened ->
            ReadingCheck(
                TextRecogniser(
                    open(fileOf(PageModel.TEXT_RECOGNISER)),
                    fileOf(PageModel.TEXT_RECOGNISER_CHARACTERS).readLines(),
                ),
                MangaOcr.open(open, fileOf),
                opened,
            )
        }

        /** The lines of [lines] whose middle lies in [box], give or take [MARGIN]. */
        fun linesIn(lines: List<Box>, box: Box): List<Box> = lines.filter {
            (it.left + it.right) / 2 in box.left - MARGIN..box.right + MARGIN &&
                (it.top + it.bottom) / 2 in box.top - MARGIN..box.bottom + MARGIN
        }

        /** [box] of [image] with a quarter of its width and height around it, at the size the spike read again at. */
        fun closeCrop(image: PageImage, box: Box): EncodedImage {
            val padX = box.width / 4 + CLOSE_PAD
            val padY = box.height / 4 + CLOSE_PAD
            return image.part(
                max(0, box.left - padX),
                max(0, box.top - padY),
                min(image.width, box.right + padX),
                min(image.height, box.bottom + padY),
                CLOSE_SIDE,
            )
        }

        /**
         * [regions] of a [width] by [height] page with each translated one whose original [doubts] read [again], the
         * original and English both replaced; a region the re-read cannot answer keeps its first reading.
         */
        suspend fun checkedRegions(
            regions: List<PageRegion>,
            width: Int,
            height: Int,
            doubts: (Box, String) -> Boolean,
            again: suspend (Box) -> Pair<String, String>?,
        ): List<PageRegion> {
            val checked = regions.filter { it.lettering.isNotBlank() && JAPANESE_TEXT.containsMatchIn(it.original) }
            var doubted = 0
            return regions.map { region ->
                val box = region.box.inPixels(width, height)
                if (region !in checked || !doubts(box, region.original)) return@map region
                doubted++
                val (original, english) = again(box) ?: return@map region
                region.copy(original = original, lettering = english)
            }.also { logged(checked.size, doubted) }
        }

        /** The engine's second transcription of [box], or null when it reads no Japanese there or fails. */
        suspend fun transcribe(engine: ReadsImages, image: PageImage, box: Box): String? = orNull {
            engine.askAboutImage(closeCrop(image, box).jpeg, TRANSCRIBE).trim().replace("\n", "")
                .takeIf { JAPANESE_TEXT.containsMatchIn(it) }
        }

        /** The engine's second transcription of [box] with its translation into [target], or null as [transcribe]. */
        suspend fun retranslate(
            engine: ReadsImages,
            image: PageImage,
            box: Box,
            target: String,
        ): Pair<String, String>? = orNull {
            val answer = AiEngine.answerObject(engine.askAboutImage(closeCrop(image, box).jpeg, retranslate(target)))
            val original = (answer["original"] as? JsonPrimitive)?.content?.trim()?.replace("\n", "")
            val translation = (answer["translation"] as? JsonPrimitive)?.content?.trim()
            if (original == null || !JAPANESE_TEXT.containsMatchIn(original) || translation.isNullOrBlank()) {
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

        private fun Box.grown(by: Int, width: Int, height: Int) =
            Box(max(0, left - by), max(0, top - by), min(width, right + by), min(height, bottom + by))
    }
}
