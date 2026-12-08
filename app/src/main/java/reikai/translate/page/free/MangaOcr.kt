package reikai.translate.page.free

import ai.onnxruntime.OrtSession
import reikai.translate.page.free.Onnx.firstOutput
import reikai.translate.page.image.Box
import reikai.translate.page.image.resample
import reikai.translate.page.model.PageModel
import java.io.File

/**
 * manga-ocr (Apache-2.0), which reads Japanese lettering from a crop: the encoder once, then the decoder a token at a
 * time over the whole sequence so far, since the exported decoder keeps no cache.
 */
internal class MangaOcr(
    private val encoder: OrtSession,
    private val decoder: OrtSession,
    private val vocab: List<String>,
) {

    /** The text in [crop] of a page whose grey levels, [width] wide, are [gray]. */
    fun read(gray: IntArray, width: Int, crop: Box): String {
        if (crop.area <= 0) return ""
        val (hidden, shape) = Onnx.floats(input(gray, width, crop), 1, 3, SIZE.toLong(), SIZE.toLong()).use {
            encoder.firstOutput(mapOf("pixel_values" to it))
        }
        val ids = mutableListOf(START.toLong())
        Onnx.floats(hidden, *shape).use { states ->
            repeat(MAX_TOKENS) {
                val (logits, logitShape) = Onnx.longs(ids.toLongArray(), 1, ids.size.toLong()).use {
                    decoder.firstOutput(mapOf("input_ids" to it, "encoder_hidden_states" to states))
                }
                val tokens = logitShape[2].toInt()
                val next = argmax(logits, from = (ids.size - 1) * tokens, count = tokens)
                if (next == END) return text(vocab, ids.map(Long::toInt))
                ids += next.toLong()
            }
        }
        return text(vocab, ids.map(Long::toInt))
    }

    companion object {
        const val SIZE = 224

        /** manga-ocr over the model files [fileOf] gives, its sessions opened through [open]. */
        fun open(open: (File) -> OrtSession, fileOf: (PageModel) -> File) = MangaOcr(
            open(fileOf(PageModel.MANGA_OCR_ENCODER)),
            open(fileOf(PageModel.MANGA_OCR_DECODER)),
            fileOf(PageModel.MANGA_OCR_VOCAB).readLines(),
        )
        private const val START = 2
        private const val END = 3

        // [PAD], [UNK], [CLS], [SEP] and [MASK]: the decoder's own marks, never text
        private const val FIRST_TEXT_TOKEN = 5
        private const val MAX_TOKENS = 300
        private val SPACE = Regex("\\s+")

        /** The crop as the model's processor makes it: grey in all three channels, [SIZE] square, scaled to -1..1. */
        fun input(gray: IntArray, width: Int, crop: Box): FloatArray {
            val plane = IntArray(crop.area) { gray[(crop.top + it / crop.width) * width + crop.left + it % crop.width] }
            val scaled = resample(plane, crop.width, crop.height, SIZE, SIZE, antialias = true)
            val one = FloatArray(scaled.size) { (scaled[it] / 255f - 0.5f) / 0.5f }
            return one + one + one
        }

        /** The decoded [ids] as text, the tokenizer's spaces dropped and its ellipsis spelled as dots. */
        fun text(vocab: List<String>, ids: List<Int>): String = ids.filter { it >= FIRST_TEXT_TOKEN }
            .joinToString("") { vocab[it] }
            .replace(SPACE, "")
            .replace("…", "...")

        private fun argmax(values: FloatArray, from: Int, count: Int): Int {
            var best = 0
            for (i in 1 until count) if (values[from + i] > values[from + best]) best = i
            return best
        }
    }
}
