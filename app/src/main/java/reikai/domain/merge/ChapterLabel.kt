package reikai.domain.merge

import reikai.domain.chapter.canonicalChapterLabel
import reikai.domain.chapter.chapterWords
import reikai.domain.chapter.eastAsianChapter
import reikai.domain.chapter.foreignChapterWords
import reikai.domain.chapter.startsNumericSubtitle
import reikai.domain.chapter.volumeNumberIn

/** Reads the label a chapter name opens with: "Chapter 12: Title", "Vol.1 Ch.14", "685 Chapter 685". */
internal object ChapterLabel {

    val plainNumber = Regex("""^[0-9]+(\.[0-9]+)?$""")

    private val partWords = setOf("part", "pt")
    private val partNumber = Regex("""\([0-9]+\)\s*$""")

    /**
     * A run of letters and digits, with a period kept only between two digits: "Chapter 5.5" is one
     * number, while "Ch.5" and "Chapter 5." lose the period. Letters glued to digits stay one token,
     * so "v11ex2" is never read as a number.
     */
    private val token = Regex("""(?:[a-z0-9]|(?<=[0-9])\.(?=[0-9]))+""")

    fun tokens(name: String): List<String> = buildList {
        val matcher = token.toPattern().matcher(name.lowercase())
        while (matcher.find()) add(matcher.group())
    }

    /** Where the label starts, past a leading volume: "Vol.1 Ch.14" from its third token, "S2 Ch.14" its second. */
    fun startOf(tokens: List<String>): Int = when {
        tokens.isEmpty() || tokens[0] in chapterWords -> 0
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
        val lower = canonicalChapterLabel(name.trim().lowercase())
        val label = foreignLabel.find(lower) ?: return lower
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
        var hasWord = false
        var number: Double? = null
        for (index in startOf(tokens) until tokens.size) {
            val word = tokens[index]
            when {
                word in chapterWords -> hasWord = true
                plainNumber.matches(word) -> {
                    val value = word.toDouble()
                    if (number != null && number != value) {
                        // A numeric subtitle ("12 - 100 Days Later") is not a second chapter label.
                        return number.takeIf {
                            hasWord && " - " in name && startsNumericSubtitle(name.substringAfter(" - ").trim())
                        }
                    }
                    number = value
                }
                else -> return number.takeIf { hasWord && word !in partWords }
            }
        }
        return number.takeIf { hasWord && !partNumber.containsMatchIn(name) }
    }
}
