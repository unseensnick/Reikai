package reikai.translate.page

import ai.onnxruntime.OrtSession
import kotlinx.coroutines.CancellationException
import logcat.LogPriority
import logcat.logcat
import reikai.translate.engine.AiContract
import reikai.translate.page.free.MangaOcr
import reikai.translate.page.free.TextRecogniser
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.image.TextBlock
import reikai.translate.page.model.PageModel
import java.io.File

/**
 * The phone's recognisers on one reading of a region: how many characters of a reading of it they read another way, and
 * whether they read none of the first one ([ReadingVote.isUnheard]), which Korean's lone recogniser never settles.
 */
internal class Vote(suspects: (String) -> Int, val isUnheard: Boolean = false) : (String) -> Int by suspects

/**
 * What the engine's second look at a region came to: its [answer], null where it gave none, and whether it [isEmpty], the
 * engine saying the region holds no text. A look that failed is none of these, so it is no [SecondLook].
 */
internal class SecondLook(val answer: AcceptedAnswer?, val isEmpty: Boolean)

/**
 * Check readings: an image-reading engine's transcription of a region set against the phone's two recognisers
 * ([ReadingVote]), or Korean against its own one, and a region they doubt read again by the engine from a close crop,
 * told nothing of what they read. Open for one batch's votes, about 155 MB held until its step ends.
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
    fun vote(page: Raster, gray: IntArray, lines: List<Box>, box: Box, first: String): Vote {
        val mine = linesIn(lines, box)
        if (MissedText.isKorean(first)) {
            val heard = korean?.read(page, mine) ?: return Vote({ 0 })
            return Vote({ reading -> ReadingVote.alone(reading, heard, first) })
        }
        val recognised = recogniser.read(page, mine)
        val read = if (mine.isEmpty()) {
            mangaOcr.read(gray, page.width, box.grown(MARGIN, within = page.bounds))
        } else {
            TextBlock(box, mine).crops(page.width, page.height).joinToString("") { mangaOcr.read(gray, page.width, it) }
        }
        return Vote(
            { reading -> ReadingVote.suspects(reading, recognised, read).size },
            isUnheard = ReadingVote.isUnheard(first, recognised, read),
        )
    }

    companion object {
        // The detector's lines a box holds: those whose middle lies within it, give or take this many pixels
        private const val MARGIN = 8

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
                AiContract.spellings(terms)

        /**
         * The check, or null when its files will not open, which never stops a page. An Error (out of memory) goes on:
         * the page would only meet it again.
         */
        fun opened(session: (PageModel) -> OrtSession, fileOf: (PageModel) -> File): ReadingCheck? = try {
            open(session, fileOf)
        } catch (e: Exception) {
            logcat(LogPriority.WARN) { "Check readings could not open: ${e.javaClass.simpleName}" }
            null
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
         * [regions] with each translated one whose original the [vote] on its box ([boxOf]) doubts read
         * [again], told which looks are used, the original and English both replaced when the re-read is accepted and
         * [better]; else it keeps its first. One that [mayGo] of which the vote [Vote.isUnheard] is read again too, and
         * goes where that finds no text: either alone can miss lettering drawn into the art.
         */
        suspend fun checkedRegions(
            regions: List<PageRegion>,
            boxOf: (PageRegion) -> Box,
            vote: (Box) -> Vote,
            mayGo: (Box) -> Boolean,
            again: suspend (Box, PageRegion, uses: (SecondLook) -> Boolean) -> SecondLook?,
        ): List<PageRegion> {
            val checked = regions.filter(::isChecked)
            var doubted = 0
            return regions.mapNotNull { region ->
                if (region !in checked) return@mapNotNull region
                val box = boxOf(region)
                val suspects = vote(box)
                // Two silent recognisers count as no doubt of any character, so silence is a doubt of its own
                val unheard = suspects.isUnheard && mayGo(box)
                if (suspects(region.original) == 0 && !unheard) return@mapNotNull region
                doubted++
                val uses = { look: SecondLook ->
                    if (look.answer == null) {
                        look.isEmpty && unheard
                    } else {
                        better(look.answer.original, region.original, suspects)
                    }
                }
                val look = again(box, region, uses)?.takeIf(uses) ?: return@mapNotNull region
                look.answer?.let(region::answeredBy)
            }.also { logged(checked.size, doubted) }
        }

        /** Whether [box] is over the art: it meets none of the [bubbles], nor a balloon the detector missed. */
        fun isOnArt(box: Box, blocks: List<TextBlock>, bubbles: List<Box>) =
            (bubbles + blocks.mapNotNull { it.bubble ?: it.balloon }).none { it.overlaps(box) }

        /**
         * Whether [region] is one [checkedRegions] has the vote on: translated, its original in an original script, and
         * not lettered in words kept for its sound marks, about which nothing more is asked.
         */
        fun isChecked(region: PageRegion) =
            region.lettering.isNotBlank() && !region.keptWords && MissedText.hasOriginal(region.original)

        /**
         * Whether the vote, as [suspects], doubts the re-read [again] less than [first]: a re-read can misread too. One
         * shorter than [first] by more than the vote's own gap is not, since the vote never counts what a reading lacks.
         */
        fun better(again: String, first: String, suspects: (String) -> Int) =
            ReadingVote.normalized(again).size >= ReadingVote.normalized(first).size - ReadingVote.MAX_INNER_GAP &&
                suspects(again) < suspects(first)

        /** The engine's second transcription of [box], or null when it reads no original text there ([orNull]). */
        suspend fun transcribe(engine: SecondReadings, image: PageImage, box: Box): String? = orNull {
            // The phone's own reading of the block stands
            engine.opinion(closeCrop(image, box).jpeg, TRANSCRIBE, stands = true) { reply ->
                MissedText.oneLine(reply).takeIf(MissedText::hasOriginal)
            }
        }

        /**
         * The engine's second transcription of [box] with its translation into [target] (by its code, [to]), only where
         * it answers the region or reads no text there: null for any other reply, the first reading left to stand.
         * [uses], given where the region has no English to stand, says which looks its asker takes; the rest are null.
         */
        suspend fun retranslate(
            engine: SecondReadings,
            image: PageImage,
            box: Box,
            target: String,
            to: String,
            terms: List<Pair<String, String>>,
            instructions: String = "",
            uses: ((SecondLook) -> Boolean)? = null,
        ): SecondLook? = orNull {
            val prompt = retranslate(target, terms, instructions)
            engine.opinion(closeCrop(image, box).jpeg, prompt, stands = uses == null) { reply ->
                RegionReply.of(reply, to, "original", MissedText::oneLine)
                    ?.takeIf { it.accepted != null || it.verdict == RegionAnswer.NO_TEXT }
                    ?.let { SecondLook(it.accepted, isEmpty = it.isBlank) }
                    ?.takeIf { uses == null || uses(it) }
            }
        }

        // A re-read is a second opinion, so one that cannot be answered keeps the first reading rather than failing the
        // page on every Retry; one the network cut off is told apart by [SecondReadings], as Retry asks only that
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
