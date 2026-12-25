package reikai.translate

import reikai.translate.ChapterTranslationService.Companion.sameLanguage
import reikai.translate.engine.TagMarkup

/**
 * The marks around a whole line of speech (「…」), which make a model write curly quotes where its JSON answer needs
 * straight ones: off the line an AI engine is sent, and the reading language's own put on its answer. Only the request
 * and its answer see the bare line; keys, kept answers and every check go by the text as it was. Which marks do it was
 * measured: translation.md, "Speech goes to an AI engine without its marks".
 */
object SpeechMarks {

    /** Which ends of a text a pair of marks stands at: both round all of it, or one of a speech over paragraphs. */
    class Ends(val opens: Boolean, val closes: Boolean)

    /** The [Ends] of [text] that [open] and [close] mark, none where what stands there pairs off inside it (「A」とB). */
    fun endsOf(text: String, open: Char, close: Char): Ends {
        if (open == close) {
            val whole = text.count { it == open } == 2 && text.first() == open && text.last() == open
            return Ends(whole, whole)
        }
        val opened = ArrayDeque<Int>()
        text.forEachIndexed { i, c ->
            if (c == open) opened.addLast(i)
            if (c == close) {
                val from = opened.removeLastOrNull()
                if (i == text.lastIndex) return Ends(from == 0 || 0 in opened, from == null || from == 0)
            }
        }
        return Ends(0 in opened, closes = false)
    }

    /** [text] as an AI engine is sent it. */
    fun bare(text: String): String = spoken(text)?.bare ?: text

    /**
     * [answer] to the [bare] of [source] with [to]'s marks where [source] has its own, a rewrite keeping those, and in
     * place of any the model wrote. One handed back untranslated is [source] again, so the echo check knows it.
     */
    fun onto(answer: String, source: String, from: String, to: String): String {
        val sent = spoken(source) ?: return answer
        val said = Line.of(answer, ANY)
        if (said.words.isBlank()) return said.bare
        if (said.bare == sent.bare && EchoedAnswers.mayEcho(said.bare, to)) return source
        val (open, close) = if (sameLanguage(from, to)) {
            sent.pair.take(1) to sent.pair.takeLast(1)
        } else {
            marksOf(to)
        }
        return said.lead + (if (sent.ends.opens) open else "") + said.words +
            (if (sent.ends.closes) close else "") + said.trail
    }

    private fun spoken(text: String) =
        Line.of(text, PROVOKING).takeIf { (it.ends.opens || it.ends.closes) && it.words.isNotBlank() }

    // A text taken apart: the tags around all of it, the marks inside those, and its words
    private class Line(val lead: String, val words: String, val trail: String, val pair: String, val ends: Ends) {
        val bare = lead + words + trail

        companion object {
            fun of(text: String, pairs: List<String>): Line {
                val line = text.trim()
                val lead = leadingTags.find(line)!!.value
                val trail = trailingTags.find(line, lead.length)!!.value
                val core = line.substring(lead.length, line.length - trail.length)
                val found = pairs.map { it to endsOf(core, it.first(), it.last()) }
                // Round all of it, else at one end, where only a pair sharing no mark with another can tell
                val (pair, ends) = found.firstOrNull { (_, ends) -> ends.opens && ends.closes }
                    ?: found.firstOrNull { (pair, ends) -> pair in PROVOKING && (ends.opens || ends.closes) }
                    ?: ("" to Ends(opens = false, closes = false))
                val from = if (ends.opens) 1 else 0
                val until = core.length - if (ends.closes) 1 else 0
                return Line(lead, core.substring(from, maxOf(from, until)).trim(), trail, pair, ends)
            }
        }
    }

    private val leadingTags = Regex("^(?:${TagMarkup.tag.pattern})*")
    private val trailingTags = Regex("(?:${TagMarkup.tag.pattern})*\\z")

    // Guillemets and straight quotes came back as sound JSON, so they stay on
    private val PROVOKING = listOf("「」", "『』", "“”", "＂＂")
    private val ANY = PROVOKING + listOf("\"\"", "«»", "„“", "„”")

    // As CLDR gives each language's quotation marks; those it lists none of ours for take the curly pair
    private fun marksOf(to: String): Pair<String, String> = when (to.substringBefore('-').lowercase()) {
        "ja" -> "「" to "」"
        "zh" -> if (to.contains("Hant", ignoreCase = true)) "「" to "」" else "“" to "”"
        "fr" -> "«\u00A0" to "\u00A0»"
        "be", "ca", "el", "es", "eu", "fa", "hy", "it", "nb", "no", "ru", "sq", "uk" -> "«" to "»"
        "bg", "cs", "de", "et", "is", "ka", "lt", "mk", "sk", "sl" -> "„" to "“"
        "hr", "hu", "pl", "ro", "sr" -> "„" to "”"
        else -> "“" to "”"
    }
}
