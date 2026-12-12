package reikai.translate.page.model

private const val MODELS_1 = "models-1"
private const val MODELS_2 = "models-2"
private const val MODELS_3 = "models-3"
private const val MODELS_4 = "models-4"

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

    // SAM 2.1 tiny (Apache-2.0) as onnx-community compressed it, each model beside the weights file it names, so both
    // keep the names they were published under

    /** SAM's image encoder: a page embedded once for every bubble cut from it. */
    SAM_ENCODER(
        "vision_encoder_int8.onnx",
        440_423,
        "d848e08b747ba44ee59b31246988528d5ecc67d1e1c0a2f5c08395c86d92176f",
        ModelCredit.SAM,
        MODELS_2,
    ),
    SAM_ENCODER_WEIGHTS(
        "vision_encoder_int8.onnx_data",
        52_573_088,
        "4359d45f8aafcbc69f945e714af7fb06b74b24c753b5af86b6a230ecd0e737bc",
        ModelCredit.SAM,
        MODELS_2,
    ),

    /** SAM's mask decoder: a bubble's shape from a box or a point on its paper. */
    SAM_DECODER(
        "prompt_encoder_mask_decoder_int8.onnx",
        289_885,
        "e53727dc441a3c8716dd4a606d5bbf920e33e7545d1a6ff843c9fb804c7d19b6",
        ModelCredit.SAM,
        MODELS_2,
    ),
    SAM_DECODER_WEIGHTS(
        "prompt_encoder_mask_decoder_int8.onnx_data",
        8_662_016,
        "fdb3179a32388267a944a416c0f992c77a138b69a4bfd94f0bbf7089430d7489",
        ModelCredit.SAM,
        MODELS_2,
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
    ;

    override val url: String get() = "$REPOSITORY/releases/download/$release/$fileName"

    companion object {
        private const val REPOSITORY = ModelCredit.FILES
    }
}
