package reikai.translate.page.replay

import eu.kanade.tachiyomi.util.lang.Hash
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import reikai.translate.engine.BoxStyle
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.page.EncodedImage
import reikai.translate.page.ImageQuestions
import reikai.translate.page.PageImage
import reikai.translate.page.image.Box
import java.util.Base64
import java.util.IdentityHashMap
import java.util.zip.DeflaterInputStream
import java.util.zip.InflaterInputStream

/** What one test page's detectors found and every answer a model gave about it, as [PageReplayRecorder] writes it. */
@Serializable
internal data class PageRecording(
    /** The series' language the page was read as, and whether its original was left under its English. */
    val from: String,
    val overlaid: Boolean,
    val model: String,
    val boxes: BoxStyle,
    /** The text detector's mask of the page's lettering ([packed]), which its lines are boxed from. */
    val lettering: String,
    /** The bubble detector's bubbles and text on the art, each left, top, right, bottom. */
    val bubbles: List<List<Int>>,
    val onArt: List<List<Int>>,
    val answers: List<RecordedAnswer> = emptyList(),
) {
    fun core(size: Int) = InflaterInputStream(Base64.getDecoder().decode(lettering).inputStream()).readBytes()
        .let { bits -> BooleanArray(size) { bits[it / 8].toInt() shr it % 8 and 1 == 1 } }

    fun json() = format.encodeToString(serializer(), this) + "\n"

    companion object {
        @OptIn(ExperimentalSerializationApi::class)
        private val format = Json {
            prettyPrint = true
            prettyPrintIndent = " "
        }

        /** [core] a bit a pixel, deflated, in base 64. */
        fun packed(core: BooleanArray): String {
            val bits = ByteArray(core.size / 8 + 1)
            core.indices.filter(core::get).forEach { bits[it / 8] = (bits[it / 8].toInt() or (1 shl it % 8)).toByte() }
            return Base64.getEncoder().encodeToString(DeflaterInputStream(bits.inputStream()).readBytes())
        }

        fun of(json: String) = format.decodeFromString(serializer(), json)
    }
}

/**
 * One answer: the part of the page it was [about], the question's opening words and its [wording]'s hash, never the
 * image's pixels, as a JPEG may differ between two machines. A null [reply] is one cut off at its cap.
 */
@Serializable
internal data class RecordedAnswer(val about: String, val asked: String, val wording: String, val reply: String?)

/** [page], each image cut from it remembered by the part of the page it shows. */
internal class NotedPage(private val page: PageImage) : PageImage by page {
    private val parts = IdentityHashMap<ByteArray, String>()

    fun partOf(jpeg: ByteArray) = parts.getValue(jpeg)

    override fun whole(maxSide: Int, maxPixels: Int) = page.whole(maxSide, maxPixels).noted("the whole page")

    override fun numbered(boxes: List<Box>, maxSide: Int, maxPixels: Int) =
        page.numbered(boxes, maxSide, maxPixels).noted("$NUMBERED ${said(boxes)}")

    override fun part(left: Int, top: Int, right: Int, bottom: Int, longSide: Int, outlines: List<Box>) =
        page.part(left, top, right, bottom, longSide, outlines)
            .noted("the part ${said(listOf(Box(left, top, right, bottom)))} outlining ${said(outlines)}")

    private fun EncodedImage.noted(part: String) = also { parts[it.jpeg] = part }

    private fun said(boxes: List<Box>) =
        boxes.joinToString(" ") { "${it.left},${it.top},${it.right},${it.bottom}" }.ifEmpty { "nothing" }

    companion object {
        const val NUMBERED = "the whole page numbered at"
    }
}

/** A question [answers] hold nothing for, which only a new recording answers. */
internal class NotRecorded(about: String, prompt: String, answers: List<RecordedAnswer>) : AssertionError(
    "asked what the recording holds no answer to, about $about" +
        when {
            answers.any { it.about == about && it.asked == openingOf(prompt) } -> " (the question is worded anew)"
            about.startsWith(NotedPage.NUMBERED) ->
                " (recorded with ${answers.firstOrNull { it.about.startsWith(NotedPage.NUMBERED) }?.about})"
            else -> ""
        } + ": \"$prompt\". If the change is meant, record the pages again: docs/dev/testing.md, " +
        "\"Replaying page readings\"",
)

/** The questions about [page] answered from [answers], one asked again getting the answer it got then, else its last. */
internal class ReplayedAnswers(
    private val page: NotedPage,
    override val boxes: BoxStyle,
    private val answers: List<RecordedAnswer>,
) : ImageQuestions {
    private val asked = mutableMapOf<Pair<String, String>, Int>()

    override suspend fun <T : Any> readAboutImage(jpeg: ByteArray, prompt: String, read: (String) -> T?): T? {
        val question = page.partOf(jpeg) to wordingOf(prompt)
        val held = answers.filter { it.about == question.first && it.wording == question.second }
        if (held.isEmpty()) throw NotRecorded(question.first, prompt, answers)
        val time = asked.merge(question, 1, Int::plus)!!
        return held[minOf(time, held.size) - 1].reply?.let(read)
    }

    override fun whyUnanswered(jpeg: ByteArray, prompt: String) = unread()
}

internal fun unread() = TranslationFailure("The answer could not be read", ErrorCode.BAD_ANSWER)

internal fun wordingOf(prompt: String) = Hash.sha256(prompt).take(12)

internal fun openingOf(prompt: String) = prompt.take(48)

internal fun List<Int>.box() = Box(this[0], this[1], this[2], this[3])

internal fun Box.listed() = listOf(left, top, right, bottom)
