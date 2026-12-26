package reikai.domain.merge

import reikai.domain.chapter.eastAsianChapter
import reikai.domain.chapter.foreignChapterWords
import reikai.domain.chapter.volumeNumberIn

/** Reads the label a chapter name opens with: "Chapter 12: Title", "Vol.1 Ch.14", "685 Chapter 685". */
internal object ChapterLabel {

    val labelWords = setOf("chapter", "ch", "chap", "episode", "ep")
    val plainNumber = Regex("""^[0-9]+(\.[0-9]+)?$""")

    private val partWords = setOf("part", "pt")
    private val partNumber = Regex("""\([0-9]+\)\s*$""")

    /**
     * A run of letters and digits, with a period kept only between two digits: "Chapter 5.5" is one
     * number, while "Ch.5" and "Chapter 5." lose the period. Letters glued to digits stay one token,
     * so "v11ex2" is never read as a number.
     */
    private val token = Regex("""(?:[a-z0-9]|(?<=[0-9])\.(?=[0-9]))+""")

    fun tokens(name: String): List<String> = token.findAll(name.lowercase()).map { it.value }.toList()

    /** Where the label starts, past a leading volume: "Vol.1 Ch.14" from its third token, "S2 Ch.14" its second. */
    fun startOf(tokens: List<String>): Int = when {
        tokens.isEmpty() -> 0
        volumeNumberIn(tokens[0]) != null -> 1
        tokens.size > 1 && plainNumber.matches(tokens[1]) && volumeNumberIn("${tokens[0]} ${tokens[1]}") != null -> 2
        else -> 0
    }

    private val foreignLabel =
        Regex("""(?<!\p{L})(?:${foreignChapterWords.joinToString("|")})\.?(?=\s*[0-9])|${eastAsianChapter.pattern}""")
    private val foreignLetter = Regex("""[\p{L}&&[^a-z]]""")

    /** [name] with a foreign chapter label in English, or null when it opens with other foreign words, as "番外 第1章"
     *  does: [tokens] would drop them and read what follows as the label. */
    private fun inEnglish(name: String): String? {
        val lower = name.lowercase()
        val label = foreignLabel.find(lower) ?: return name
        if (foreignLetter.containsMatchIn(lower.substring(0, label.range.first))) return null
        return lower.replaceRange(label.range, " chapter ${label.groupValues[1]} ")
    }

    /**
     * The chapter number [name] says it is, or null when it does not say one plainly: no chapter word
     * ("7 Deadly Sins"), two numbers that disagree ("Chapter 523 - 517"), or one part of a chapter
     * ("Chapter 45 Part 2", "Chapter 2 (2)").
     */
    fun chapterNumber(name: String): Double? {
        val tokens = tokens(inEnglish(name) ?: return null)
        val rest = tokens.drop(startOf(tokens))
        val label = rest.takeWhile { it in labelWords || plainNumber.matches(it) }
        if (label.none { it in labelWords } || rest.getOrNull(label.size) in partWords) return null
        if (label.size == rest.size && partNumber.containsMatchIn(name)) return null
        return label.filter(plainNumber::matches).map(String::toDouble).distinct().singleOrNull()
    }
}
