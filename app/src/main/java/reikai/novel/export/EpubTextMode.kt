package reikai.novel.export

import org.jsoup.Jsoup
import reikai.novel.translate.TranslationSegments

/** What text an exported book holds: the stored chapter, its translation, or each original with its translation. */
enum class EpubTextMode {
    ORIGINAL,
    TRANSLATED,
    BOTH,
    ;

    companion object {
        /**
         * [translated] with each translated stretch put after its original, in the same block, the translation marked
         * by [TRANSLATION_CLASS]; `data-rk-src="N"` names [originals]`[N]`, as the kernel's rebuild marks them.
         */
        fun both(translated: String, originals: List<String>): String {
            val document = Jsoup.parseBodyFragment(translated).apply { outputSettings().prettyPrint(false) }
            val body = document.body()
            body.select("span[${TranslationSegments.SOURCE_ATTR}]").forEach { span ->
                val original = originals.getOrNull(span.attr(TranslationSegments.SOURCE_ATTR).toIntOrNull() ?: -1)
                    ?: return@forEach
                span.addClass(TRANSLATION_CLASS).before(original).before("<br>")
            }
            return body.html()
        }

        const val TRANSLATION_CLASS = "rk-translation"
    }
}
