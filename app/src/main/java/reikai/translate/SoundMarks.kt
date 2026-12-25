package reikai.translate

/**
 * The letters that say no word: small tsu, the marks that draw a sound out, and the voicing marks written after them. A
 * line of them alone (「……っ！」) has nothing to translate, so its punctuation is its answer, and no engine is asked
 * for it. A vowel, small ones included, is a sound with letters (あ, ぁ, え, 네), so never one.
 */
object SoundMarks {
    /**
     * What [text] reads as in [to]: its punctuation and tags, a dash for each mark drawing a sound out, an ellipsis where
     * no more than brackets is left. Null where it has a word, a digit or another letter, no mark, or one [to] writes.
     */
    fun answerTo(text: String, to: String): String? {
        val plain = TranslationSegments.plainOf(text)
        val rest = plain.filterNot { it in if (isJapanese(to)) KOREAN_LONG else MARKS }
        if (!letter.containsMatchIn(plain) || spoken.containsMatchIn(rest)) return null
        val read = text.map { if (it in LONG) DASH else it }.filterNot { it in MARKS }.joinToString("")
        if (visible.containsMatchIn(TranslationSegments.plainOf(read))) return read
        val at = text.indexOfFirst { it in MARKS }
        return text.take(at) + ELLIPSIS + text.drop(at).filterNot { it in MARKS }
    }

    private fun isJapanese(language: String) = language.substringBefore('-').equals("ja", ignoreCase = true)

    private const val KOREAN_LONG = "ㅡ"
    private const val LONG = "ーｰ$KOREAN_LONG"
    private const val MARKS = "っッｯ\u3099\u309A\u309B\u309C\uFF9E\uFF9F$LONG"
    private const val DASH = '\u2014'
    private const val ELLIPSIS = "…"

    private val letter = Regex("\\p{L}")
    private val spoken = Regex("[\\p{L}\\p{N}]")
    private val visible = Regex("[^\\s\\p{Z}\\p{Ps}\\p{Pe}\\p{Pi}\\p{Pf}\\p{Cc}\\p{Cf}\\p{Mn}\"']")
}
