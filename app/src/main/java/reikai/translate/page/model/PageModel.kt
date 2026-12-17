package reikai.translate.page.model

private const val MODELS_1 = "models-1"
private const val MODELS_2 = "models-2"
private const val MODELS_3 = "models-3"
private const val MODELS_4 = "models-4"
private const val MODELS_5 = "models-5"
private const val MODELS_6 = "models-6"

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
    /** The work it is made from, credited on the licences screen. */
    val credit: ModelCredit,
    /** The release the file belongs to; a changed file is a new release, never a file replaced in place. */
    private val release: String = MODELS_1,
) : ModelFile {
    /** PaddleOCR's PP-OCRv5 mobile text detector (Apache-2.0): where the lettering is. */
    TEXT_DETECTOR(
        "ppocrv5_det.onnx",
        4_826_518,
        "a431985659dc921974177a95adcfbb90fd9e51989a5e04d70d0b75f597b6e61d",
        ModelCredit.PP_OCR,
    ),

    /** manga-ocr's image encoder (Apache-2.0), exported to ONNX and compressed to int8. */
    MANGA_OCR_ENCODER(
        "mangaocr_encoder_int8.onnx",
        86_967_805,
        "2c56cd3466b2671efed0f20e5c53b478ea2d7b0d55cf92c4d31ea08583e27b0d",
        ModelCredit.MANGA_OCR,
    ),

    /** manga-ocr's text decoder (CC BY-SA 4.0, from BERT base Japanese), exported as its encoder. */
    MANGA_OCR_DECODER(
        "mangaocr_decoder_int8.onnx",
        29_627_952,
        "8eddd6678ec26b6b66ad9097792f3329717d7ea01c1a1324324c50c037ec138a",
        ModelCredit.BERT_JAPANESE,
    ),

    /** manga-ocr's tokens by id (CC BY-SA 4.0, as the decoder), which turn its ids back into text. */
    MANGA_OCR_VOCAB(
        "mangaocr_vocab.txt",
        24_072,
        "344fbb6b8bf18c57839e924e2c9365434697e0227fac00b88bb4899b78aa594d",
        ModelCredit.BERT_JAPANESE,
    ),

    /**
     * comic-translate's RT-DETR-v2 detector (Apache-2.0), tuned on manga, webtoons, manhua and comics: each speech
     * bubble's box, which the reader groups a bubble's lines by and the erase takes the bubble's shape within.
     */
    BUBBLE_DETECTOR(
        "detector-v4-s_int8.onnx",
        11_120_765,
        "5fe9e4f576e49d4e7e8b0e029d6d3cdc252abd4694113e1cae120e62c931ea79",
        ModelCredit.COMIC_DETECTOR,
        MODELS_5,
    ),

    /** LaMa as dreMaz tuned it on manga and anime (MIT, from Big LaMa, Apache-2.0): the art behind erased lettering. */
    LAMA(
        "lama_manga.onnx",
        208_244_411,
        "d88053fe8a1b412f67af091dd84bfd02dd7a0750d153f5d9aad55a84662472d5",
        ModelCredit.LAMA,
        MODELS_3,
    ),

    /** PaddleOCR's PP-OCRv5 mobile text recogniser (Apache-2.0): one line of lettering read, for Check readings. */
    TEXT_RECOGNISER(
        "ppocrv5_rec.onnx",
        16_534_782,
        "da72dc72ca4dc220df0dfde68c1dedc31c58d3e76a25871122e5056227d50092",
        ModelCredit.PP_OCR,
        MODELS_4,
    ),

    /** The recogniser's characters, one a line, by output class less the blank before them. */
    TEXT_RECOGNISER_CHARACTERS(
        "ppocrv5_rec_dict.txt",
        74_012,
        "d1979e9f794c464c0d2e0b70a7fe14dd978e9dc644c0e71f14158cdf8342af1b",
        ModelCredit.PP_OCR,
        MODELS_4,
    ),

    /** PaddleOCR's PP-OCRv5 Korean text recogniser (Apache-2.0): Check readings' one vote on a Korean line. */
    KOREAN_RECOGNISER(
        "ppocrv5_korean_rec.onnx",
        13_418_787,
        "92f0b7785e64fc9090106a241cf4c1eb97472824558272751b88a2a4476d3a08",
        ModelCredit.PP_OCR,
        MODELS_6,
    ),

    /** The Korean recogniser's characters, as [TEXT_RECOGNISER_CHARACTERS] are the other's. */
    KOREAN_RECOGNISER_CHARACTERS(
        "ppocrv5_korean_rec_dict.txt",
        47_451,
        "a88071c68c01707489baa79ebe0405b7beb5cca229f4fc94cc3ef992328802d7",
        ModelCredit.PP_OCR,
        MODELS_6,
    ),
    ;

    override val url: String get() = "$REPOSITORY/releases/download/$release/$fileName"

    companion object {
        private const val REPOSITORY = ModelCredit.FILES
    }
}
