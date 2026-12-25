package reikai.translate

import eu.kanade.tachiyomi.util.lang.Hash

/**
 * What answered a text or a page of a chapter, noted in its units file beside the answers. A key is made from
 * everything sent, so an answer paid for before the engine, its model, the prompt or the language read from changed
 * cannot be named from the settings since; by its note it is found and still counts. [key] is the answer's own (a page's
 * file key), [engine] who gave it, and [under] what it was asked under but for the glossary ([underOf]).
 */
data class KeptNote(val under: String, val key: String, val engine: String) {

    fun encoded() = listOf(under, key, engine).joinToString(SEPARATOR)

    companion object {
        private const val PREFIX = "kept:"
        private const val SEPARATOR = "\t"

        /**
         * Where [text]'s note is kept, a rewrite of a text in the reading language apart from its translation, and one
         * asked alone (the chapter's name) apart from a line of the chapter that reads the same.
         */
        fun ofText(text: String, spec: ChapterJobSpec) = PREFIX + (if (spec.from == spec.to) "rewrite:" else "") +
            (if (spec.alone) "alone:" else "") + Hash.sha256(text).take(SHORT)

        /**
         * Where the note of page [index] whose image is [hash] is kept, one [cleaned] apart from one translated: by its
         * place too, as its file is, since two pages of a chapter can be the same image.
         */
        fun ofPage(index: Int, hash: String, cleaned: Boolean) =
            PREFIX + (if (cleaned) "cleaned:" else "page:") + "$index:" + hash.take(SHORT)

        fun isNote(key: String) = key.startsWith(PREFIX)

        fun of(stored: String?): KeptNote? = stored?.split(SEPARATOR, limit = 3)?.takeIf { it.size == 3 }
            ?.let { (under, key, engine) -> KeptNote(under, key, engine) }

        /**
         * What [spec] asks under, and a page's [more]. Not the glossary: a changed name is meant to reach the text, so an
         * answer that only it put out of reach is asked again.
         */
        fun underOf(spec: ChapterJobSpec, more: List<String?> = emptyList()) =
            Hash.sha256((spec.sentInputs + more.map { it.orEmpty() }).joinToString("\u0000")).take(SHORT)

        private const val SHORT = 24
    }
}
