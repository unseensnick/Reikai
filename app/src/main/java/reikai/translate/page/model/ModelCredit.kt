package reikai.translate.page.model

/**
 * A work the page models are made from, as the licences screen credits it. A share-alike licence binds what is
 * made from the work too, so the screen says so. The model repository's README records each file's changes.
 */
enum class ModelCredit(
    val title: String,
    val maker: String,
    val licence: String,
    val link: String,
    val shareAlike: Boolean = false,
) {
    PP_OCR("PP-OCRv5", "PaddlePaddle", APACHE, "https://github.com/PaddlePaddle/PaddleOCR"),
    MANGA_OCR("Manga OCR", "kha-white", APACHE, "https://github.com/kha-white/manga_ocr"),
    BERT_JAPANESE(
        "BERT base Japanese, in Manga OCR's text decoder",
        "Tohoku NLP Group, kha-white",
        "CC BY-SA 4.0",
        "https://huggingface.co/cl-tohoku/bert-base-japanese-char-v2",
        shareAlike = true,
    ),
    COMIC_DETECTOR(
        "Comic text and bubble detector",
        "ogkalu, from RT-DETR-v2 by Wenyu Lv et al.",
        APACHE,
        "https://huggingface.co/ogkalu/comic-text-and-bubble-detector",
    ),
    LAMA(
        "LaMa, tuned on manga and anime",
        "dreMaz, from Big LaMa by Roman Suvorov et al.",
        "MIT, $APACHE",
        "https://huggingface.co/dreMaz/AnimeMangaInpainting",
    ),
    ;

    companion object {
        /** Where every model file is published, with its source, changes and licence. */
        const val FILES = "https://github.com/unseensnick/reikai-models"

        /** Each work a model [PageModels] can fetch is made from, once, in the order the files are listed. */
        val fetched: List<ModelCredit> get() = PageModel.entries.map { it.credit }.distinct()
    }
}

private const val APACHE = "Apache-2.0"
