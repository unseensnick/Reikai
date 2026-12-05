package reikai.domain.translate

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * A saved instruction for an AI engine, with `{SOURCE_LANG}` and `{TARGET_LANG}` filled in when sent. A [rewrite]
 * prompt polishes text already in the target language, so it runs where translation would be skipped, and only for a
 * novel set to translate (never one following the global switch).
 */
@Serializable
data class TranslationPrompt(val id: String, val name: String, val text: String, val rewrite: Boolean = false) {

    companion object {
        const val TRANSLATE = "translate"
        const val POLISH = "polish"

        /** From Tsundoku's default prompt (tsundoku d73638cd0, Apache-2.0). */
        const val TRANSLATE_TEXT = """You are a professional translator specializing in novel/fiction translation. Translate the following text from {SOURCE_LANG} to {TARGET_LANG}.
Rules:
- Maintain the author's writing style and tone
- Keep character names consistent
- Do not summarize, merge, or split the text
- Do not add explanations or notes"""

        const val POLISH_TEXT = """You are an editor polishing a machine translation of a novel. Rewrite the following text into fluent, natural {TARGET_LANG}.
Rules:
- Keep the meaning, the events and every detail
- Keep character names consistent
- Do not summarize, merge, or split the text
- Do not add explanations or notes"""

        val BUILT_IN = listOf(
            TranslationPrompt(TRANSLATE, "Translate", TRANSLATE_TEXT),
            TranslationPrompt(POLISH, "Polish machine translation", POLISH_TEXT, rewrite = true),
        )

        private val json = Json { ignoreUnknownKeys = true }
        private val listSerializer = ListSerializer(serializer())

        fun encode(prompts: List<TranslationPrompt>): String = json.encodeToString(listSerializer, prompts)

        /** The saved list, Translate always in it, since it is what every other choice falls back to. */
        fun decode(text: String): List<TranslationPrompt> {
            val saved = runCatching { json.decodeFromString(listSerializer, text) }.getOrElse { BUILT_IN }
            return if (saved.any { it.id == TRANSLATE }) saved else BUILT_IN.take(1) + saved
        }
    }
}
