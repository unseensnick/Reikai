package reikai.domain.chapter

/** One fallback per source. A multilingual catalogue supplies no evidence about an individual release. */
class ChapterLanguage(language: String?) {
    val code = language?.trim()?.lowercase()?.replace('_', '-')?.takeUnless { it in unspecified }
        // IReader's sources call Japanese by its country.
        ?.let { if (it == "jp") "ja" else it }
    private val fallback = if (code == null) ChapterMatch.Empty else ChapterMatch(language = code)

    fun resolve(match: ChapterMatch): ChapterMatch {
        if (match === ChapterMatch.Empty) return fallback
        if (match.language != null && match.language.trim().lowercase() !in unspecified) return match
        return if (match.language == code) match else match.copy(language = code)
    }

    private companion object {
        val unspecified = setOf("", "und", "unknown", "all", "multi", "mul", "other", "zxx")
    }
}
