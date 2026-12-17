package reikai.translate.page

import eu.kanade.tachiyomi.util.lang.Hash
import reikai.translate.TranslationStorage
import reikai.translate.engine.AiEngine

/**
 * The engine's answers to questions about page images, kept in the translation cache as each comes, so a run cut short
 * by a failure or a pause pays only for what it never got an answer to. [readKey] names what decides an answer beyond
 * the image and the question: the reader's engine and model, and the chapter's epoch, so Translate again asks afresh.
 */
internal class ImageAnswers(private val session: TranslationStorage.Session, private val readKey: String) {
    private val asked = mutableSetOf<String>()

    /** An answer [usable] refuses is neither kept nor replayed, so Retry asks that question again. */
    suspend fun of(jpeg: ByteArray, prompt: String, usable: (String) -> Boolean, ask: suspend () -> String): String {
        // The series' names a question lists stay out of its key, so a name learned or edited since never pays again for
        // an answer already given, as a kept page is not read again for one
        val question = prompt.substringBefore(AiEngine.SPELLINGS).substringBefore(AiEngine.NAMES)
        val key = Hash.sha256(listOf(readKey, Hash.sha256(jpeg), question).joinToString("\u0000"))
        // A question asked twice in one run is one whose answer could not be used, so the second time it goes out
        if (asked.add(key)) session.get(listOf(key))[key]?.takeIf(usable)?.let { return it }
        return ask().also { if (usable(it)) session.put(mapOf(key to it)) }
    }
}
