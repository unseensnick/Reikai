package reikai.domain.translate

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * A saved instruction for an AI engine, with `{SOURCE_LANG}` and `{TARGET_LANG}` filled in when sent. A [rewrite]
 * prompt rewrites text already in the target language, as Improve English picks it ([ImproveEnglish]); it is never
 * sent to translate.
 */
@Serializable
data class TranslationPrompt(val id: String, val name: String, val text: String, val rewrite: Boolean = false) {

    companion object {
        const val TRANSLATE = "translate"
        const val POLISH = "polish"
        const val FIX = "fix"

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

        /** From the English fix measured in the manga spike, which changed no acceptable line and kept every name. */
        const val FIX_TEXT = """You are an editor fixing broken {TARGET_LANG} left by machine translation. For each text:
- If it is broken (wrong grammar, word order or word forms), rewrite it as natural {TARGET_LANG} with the same meaning, in about the same length, keeping its tone, case and punctuation style
- If it is already acceptable, including slang, interjections and casual speech, return it exactly as given
- Keep character names and terms exactly as written
- Do not add explanations or notes"""

        val BUILT_IN = listOf(
            TranslationPrompt(TRANSLATE, "Translate", TRANSLATE_TEXT),
            TranslationPrompt(FIX, "Fix broken lines", FIX_TEXT, rewrite = true),
            TranslationPrompt(POLISH, "Smooth everything", POLISH_TEXT, rewrite = true),
        )

        /** The rewrite Improve English uses where nothing else is picked. */
        val FIX_PROMPT = BUILT_IN.first { it.id == FIX }

        /**
         * Always in the list and always of their built-in kind, since translating falls back to Translate and Improve
         * English to Fix broken lines.
         */
        val REQUIRED = BUILT_IN.filter { it.id == TRANSLATE || it.id == FIX }

        fun isRequired(prompt: TranslationPrompt): Boolean = REQUIRED.any { it.id == prompt.id }

        private val json = Json { ignoreUnknownKeys = true }
        private val listSerializer = ListSerializer(serializer())

        fun encode(prompts: List<TranslationPrompt>): String = json.encodeToString(listSerializer, prompts)

        /** The saved list, with the [REQUIRED] prompts put back, each of its built-in kind. */
        fun decode(text: String): List<TranslationPrompt> {
            val saved = runCatching { json.decodeFromString(listSerializer, text) }.getOrElse { BUILT_IN }
            val withTranslate = if (saved.any { it.id == TRANSLATE }) saved else BUILT_IN.take(1) + saved
            val withBoth = if (withTranslate.any { it.id == FIX }) withTranslate else withTranslate + FIX_PROMPT
            return withBoth.map(::withRequiredKind)
        }

        internal fun withRequiredKind(prompt: TranslationPrompt): TranslationPrompt =
            REQUIRED.firstOrNull { it.id == prompt.id }?.let { prompt.copy(rewrite = it.rewrite) } ?: prompt
    }
}

/**
 * The prompt list with the two choices made from it: [translateId] (never a rewrite) and [improveId] (a rewrite, blank
 * for off). An edit keeps both pointing at a prompt of their kind, else back at Translate or Fix broken lines.
 */
data class PromptChoices(val prompts: List<TranslationPrompt>, val translateId: String, val improveId: String) {

    /** Saves [prompt] in its place, or as a new one at the end; a required prompt keeps its kind. */
    fun save(prompt: TranslationPrompt): PromptChoices {
        val saved = TranslationPrompt.withRequiredKind(prompt)
        val at = prompts.indexOfFirst { it.id == saved.id }
        return copy(prompts = if (at >= 0) prompts.toMutableList().also { it[at] = saved } else prompts + saved)
            .settled()
    }

    fun delete(prompt: TranslationPrompt): PromptChoices = if (TranslationPrompt.isRequired(prompt)) {
        this
    } else {
        copy(prompts = prompts.filter { it.id != prompt.id }).settled()
    }

    /** [prompt], deleted from [before], put back in its place there and picked again wherever it was picked. */
    fun undelete(prompt: TranslationPrompt, before: PromptChoices): PromptChoices {
        val at = before.prompts.indexOfFirst { it.id == prompt.id }.coerceIn(0, prompts.size)
        return copy(
            prompts = prompts.take(at) + prompt + prompts.drop(at),
            translateId = if (before.translateId == prompt.id) prompt.id else translateId,
            improveId = if (before.improveId == prompt.id) prompt.id else improveId,
        )
    }

    private fun settled() = copy(
        translateId = translateId.takeIf { id -> prompts.any { it.id == id && !it.rewrite } }
            ?: TranslationPrompt.TRANSLATE,
        improveId = improveId.takeIf { id -> id.isBlank() || prompts.any { it.id == id && it.rewrite } }
            ?: TranslationPrompt.FIX,
    )
}
