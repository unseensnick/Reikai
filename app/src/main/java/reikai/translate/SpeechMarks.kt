package reikai.translate

import android.icu.util.LocaleData
import android.icu.util.ULocale
import android.os.Build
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
    class Ends(val opens: Boolean, val closes: Boolean) {
        val whole get() = opens && closes
    }

    /**
     * The [Ends] of [text] that [open] and [close] mark, none where what stands there pairs off inside it (「A」とB) or is
     * an apostrophe.
     */
    fun endsOf(text: String, open: Char, close: Char): Ends {
        val marks = text.indices.filter { (text[it] == open || text[it] == close) && !isApostrophe(text, it) }
        if (open == close) return (marks == listOf(0, text.lastIndex)).let { Ends(it, it) }
        val opened = ArrayDeque<Int>()
        var closes = false
        marks.forEach { i ->
            if (text[i] == open) {
                opened.addLast(i)
            } else {
                val from = opened.removeLastOrNull()
                if (i == text.lastIndex) {
                    if (from == 0) return Ends(opens = true, closes = true)
                    closes = from == null
                }
            }
        }
        return Ends(0 in opened, closes)
    }

    private fun isApostrophe(text: String, at: Int) = text[at] in "'’" && at > 0 && text[at - 1].isLetter()

    /** [text] as an AI engine is sent it. */
    fun bare(text: String): String = spoken(text)?.bare ?: text

    /**
     * [answer] to the [bare] of [source] with [to]'s marks where [source] has its own, a rewrite keeping those, and in
     * place of any the model wrote. One handed back untranslated is [source] again, so the echo check knows it.
     */
    fun onto(answer: String, source: String, from: String, to: String): String {
        val sent = spoken(source) ?: return answer
        // Of speech, quotation marks of any kind round all of the answer are the ones it was sent without
        val said = Line.of(answer) { core ->
            val (open, close) = (core.firstOrNull() ?: ' ') to (core.lastOrNull() ?: ' ')
            endsOf(core, open, close)
                .takeIf { it.whole && open in QUOTES && close in QUOTES && open in SINGLE == close in SINGLE }
        }
        if (said.words.isBlank()) return said.bare
        if (TargetScripts.isHandedBack(sent.bare, said.bare, to) && EchoedAnswers.mayEcho(said.bare, to)) return source
        return marked(said, sent, from, to)
    }

    /**
     * [text], speech with no word in it (「……」), as it reads in [to], marks inside its own kept: no engine is asked for it,
     * so nothing else marks it.
     */
    fun wordless(text: String, from: String, to: String): String =
        spoken(text)?.takeUnless { it.words.all(QUOTES::contains) }?.let { marked(it, it, from, to) } ?: text

    // [said] with [to]'s marks at the ends [sent] has its own, a rewrite keeping those
    private fun marked(said: Line, sent: Line, from: String, to: String): String {
        val (open, close) = if (sameLanguage(from, to)) sent.open to sent.close else marksOf(to)
        return said.lead + open.takeIf { sent.open.isNotEmpty() }.orEmpty() + said.words +
            close.takeIf { sent.close.isNotEmpty() }.orEmpty() + said.trail
    }

    // Android 8 keeps its locale data to itself, so there every language takes the curly pair
    private fun marksOf(language: String): Pair<String, String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val data = LocaleData.getInstance(ULocale.forLanguageTag(language))
            data.getDelimiter(LocaleData.QUOTATION_START) to data.getDelimiter(LocaleData.QUOTATION_END)
        } else {
            "“" to "”"
        }

    private fun spoken(text: String) = Line.of(text) { core ->
        PROVOKING.map { endsOf(core, it[0], it[1]) }.firstOrNull { it.whole }
            ?: BRACKETS.map { endsOf(core, it[0], it[1]) }.firstOrNull { it.opens || it.closes }
    }.takeIf { it.open + it.close != "" && it.words.isNotBlank() }

    // A text taken apart: the tags around all of it, the marks inside those, and its words
    private class Line(val lead: String, val open: String, val words: String, val close: String, val trail: String) {
        val bare = lead + words + trail

        companion object {
            fun of(text: String, marksOf: (String) -> Ends?): Line {
                val line = text.trim()
                val lead = leadingTags.find(line)!!.value
                val trail = trailingTags.find(line, lead.length)!!.value
                val core = line.substring(lead.length, line.length - trail.length)
                val ends = marksOf(core)
                val open = if (ends?.opens == true) core.take(1) else ""
                val close = if (ends?.closes == true) core.takeLast(1) else ""
                return Line(lead, open, core.removePrefix(open).removeSuffix(close).trim(), close, trail)
            }
        }
    }

    private val leadingTags = Regex("^(?:${TagMarkup.tag.pattern})*")
    private val trailingTags = Regex("(?:${TagMarkup.tag.pattern})*\\z")

    // Only a bracket shows which way it faces, so only these are taken off at one end: ” opens speech, closes „ or ends
    // a quote inside a line, by language
    private val BRACKETS = listOf("「」", "『』")

    // Guillemets and straight quotes came back as sound JSON, so they stay on
    private val PROVOKING = BRACKETS + listOf("“”", "＂＂")

    // Unicode's quotation marks
    private const val SINGLE = "'‘’‚‛‹›＇"
    private const val QUOTES = "$SINGLE\"«»“”„‟⹂「」『』〝〞〟﹁﹂﹃﹄＂｢｣"
}
