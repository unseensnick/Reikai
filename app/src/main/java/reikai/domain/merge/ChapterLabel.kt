package reikai.domain.merge

/** Reads the label a chapter name opens with: "Chapter 12: Title", "Vol.1 Ch.14", "685 Chapter 685". */
internal object ChapterLabel {

    val labelWords = setOf("chapter", "ch", "chap", "episode", "ep")
    val volumeWords = setOf("volume", "vol")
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

    /** Where the label starts, past a leading volume: "Vol.1 Ch.14" is labelled from its third token. */
    fun startOf(tokens: List<String>): Int = if (volumeNumber(tokens) != null) 2 else 0

    /** The volume [name] opens with, or null: 1 for "Vol.1 Ch.14". */
    fun volume(name: String): Double? = volumeNumber(tokens(name))

    private fun volumeNumber(tokens: List<String>): Double? =
        tokens.getOrNull(1)?.takeIf { tokens[0] in volumeWords && plainNumber.matches(it) }?.toDouble()

    /**
     * The chapter number [name] says it is, or null when it does not say one plainly: no chapter word
     * ("7 Deadly Sins"), two numbers that disagree ("Chapter 523 - 517"), or one part of a chapter
     * ("Chapter 45 Part 2", "Chapter 2 (2)").
     */
    fun chapterNumber(name: String): Double? {
        val tokens = tokens(name)
        val rest = tokens.drop(startOf(tokens))
        val label = rest.takeWhile { it in labelWords || plainNumber.matches(it) }
        if (label.none { it in labelWords } || rest.getOrNull(label.size) in partWords) return null
        if (label.size == rest.size && partNumber.containsMatchIn(name)) return null
        return label.filter(plainNumber::matches).map(String::toDouble).distinct().singleOrNull()
    }
}
