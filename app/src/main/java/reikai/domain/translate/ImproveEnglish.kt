package reikai.domain.translate

/**
 * Whether a chapter already in the reading language is rewritten, and with which rewrite prompt, for both content
 * types. On or off is the chapter's own, else its scanlation group's, else the series', else the global setting; the
 * wording is the series' own rewrite prompt, else the global one, else Fix broken lines.
 */
object ImproveEnglish {

    /** Where Improve English is set: a whole series, one scanlation group in it, or one chapter. */
    sealed interface Scope {
        data object Series : Scope

        data class Group(val name: String) : Scope

        data class Chapter(val url: String) : Scope
    }

    /**
     * What the reader's Improve English menu shows for the chapter at [chapterUrl]: each scope's own setting, null
     * where it follows the wider one, and the chapter's scanlation [group], null where it names none.
     */
    data class Menu(
        val chapterUrl: String,
        val chapter: Boolean?,
        val group: String?,
        val groupOn: Boolean?,
        val series: Boolean?,
    )

    fun menu(own: EntryTranslationSettings?, chapterUrl: String, group: String?): Menu {
        val named = named(group)
        return Menu(
            chapterUrl,
            own?.chapterFix?.get(chapterUrl),
            named,
            named?.let {
                own?.groupFix?.get(it)
            },
            own?.fixEnglish,
        )
    }

    /** The rewrite for the chapter at [chapterUrl] by [group], or null to show it as written. */
    fun prompt(
        prompts: List<TranslationPrompt>,
        global: String,
        own: EntryTranslationSettings?,
        chapterUrl: String,
        group: String?,
    ): TranslationPrompt? = if (isOn(global, own, chapterUrl, group)) wording(prompts, global, own) else null

    fun isOn(global: String, own: EntryTranslationSettings?, chapterUrl: String, group: String?): Boolean =
        own?.chapterFix?.get(chapterUrl)
            ?: named(group)?.let { own?.groupFix?.get(it) }
            ?: own?.fixEnglish
            ?: global.isNotBlank()

    // A chapter with no group, or a blank one, follows the series rather than a setting every ungrouped chapter shares
    private fun named(group: String?) = group?.takeIf { it.isNotBlank() }

    fun wording(prompts: List<TranslationPrompt>, global: String, own: EntryTranslationSettings?): TranslationPrompt {
        fun rewrite(id: String?) = prompts.firstOrNull { it.id == id && it.rewrite }
        return rewrite(own?.improvePromptId) ?: rewrite(global) ?: rewrite(TranslationPrompt.FIX)
            ?: TranslationPrompt.FIX_PROMPT
    }
}
