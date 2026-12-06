package reikai.translate.page.model

/** A file fetched and checked by [ModelDownloader]. */
interface ModelFile {
    val fileName: String
    val bytes: Long
    val sha256: String
    val url: String
}

/**
 * A file the page pipeline runs, kept in Reikai's model repository (`unseensnick/reikai-models`) and pinned here by
 * its SHA-256, so a file swapped or cut short on the way is never loaded. The repository's README lists each file's
 * source and licence.
 */
enum class PageModel(
    override val fileName: String,
    override val bytes: Long,
    override val sha256: String,
) : ModelFile {
    /** PaddleOCR's PP-OCRv5 mobile text detector (Apache-2.0): where the lettering is. */
    TEXT_DETECTOR(
        "ppocrv5_det.onnx",
        4_826_518,
        "a431985659dc921974177a95adcfbb90fd9e51989a5e04d70d0b75f597b6e61d",
    ),

    /** manga-ocr's image encoder (Apache-2.0), exported to ONNX and compressed to int8. */
    MANGA_OCR_ENCODER(
        "mangaocr_encoder_int8.onnx",
        86_967_805,
        "2c56cd3466b2671efed0f20e5c53b478ea2d7b0d55cf92c4d31ea08583e27b0d",
    ),

    /** manga-ocr's text decoder, as its encoder. */
    MANGA_OCR_DECODER(
        "mangaocr_decoder_int8.onnx",
        29_627_952,
        "8eddd6678ec26b6b66ad9097792f3329717d7ea01c1a1324324c50c037ec138a",
    ),

    /** manga-ocr's tokens, by id, which turn the decoder's ids back into text. */
    MANGA_OCR_VOCAB(
        "mangaocr_vocab.txt",
        30_216,
        "5cb5c5586d98a2f331d9f8828e4586479b0611bfba5d8c3b6dadffc84d6a36a3",
    ),
    ;

    override val url: String get() = "$REPOSITORY/releases/download/$RELEASE/$fileName"

    companion object {
        private const val REPOSITORY = "https://github.com/unseensnick/reikai-models"

        /** The release these files belong to; a changed file is a new release, never a file replaced in place. */
        const val RELEASE = "models-1"
    }
}
