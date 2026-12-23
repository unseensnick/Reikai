package reikai.domain.translate

/**
 * What the user's tone, content and style choices add to a translate prompt, as IReader's context instructions do. Each
 * default adds nothing, so a prompt, and every cache key built on it, stays as it was until one is picked.
 */
data class PromptStyle(val tone: String = NEUTRAL, val content: String = GENERAL, val preserve: Boolean = false) {

    /**
     * [prompt] with a rule for each choice made, in the built-in prompts' list style; what is being read only for
     * [prose], since a manga page's texts are bubbles and sound effects whatever the series.
     */
    fun on(prompt: String, prose: Boolean): String {
        val rules = listOfNotNull(TONES[tone], CONTENTS[content]?.takeIf { prose }, PRESERVE.takeIf { preserve })
        return prompt + rules.joinToString("") { "\n- $it" }
    }

    companion object {
        const val NEUTRAL = "neutral"
        const val GENERAL = "general"
        const val FORMAL = "formal"
        const val CASUAL = "casual"
        const val HUMOROUS = "humorous"
        const val LITERARY = "literary"
        const val CONVERSATIONAL = "conversational"
        const val POETIC = "poetic"

        val TONES = mapOf(
            // Each overrides keeping the original's tone, which the built-in Translate prompt asks for
            FORMAL to "Write in formal language, even where the original is casual",
            CASUAL to
                "Write in casual, everyday language, as if speaking to a friend, even where the original is formal",
            HUMOROUS to "Keep the original's humor and light tone wherever it has them",
        )
        val CONTENTS = mapOf(
            LITERARY to "This is literary prose: keep its imagery, rhythm and flow",
            CONVERSATIONAL to "This is mostly dialogue: keep it natural, as people speak",
            POETIC to "This is poetry: keep its rhythm and imagery, and its rhyme where it has any",
        )
        const val PRESERVE = "Carefully preserve the original's style, voice and narrative techniques"
    }
}
