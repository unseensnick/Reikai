package reikai.translate

import org.jsoup.Jsoup
import org.jsoup.nodes.Comment
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import reikai.domain.novel.text.TextSegments
import reikai.translate.engine.TagMarkup
import reikai.translate.engine.TagMarkup.tag
import java.util.Locale

/**
 * A chapter cut into the prose an engine translates, and the way back. One stretch of inline text between
 * block edges, breaks, pictures and blank lines is one unit, in sentence groups when long. Its inline
 * formatting travels as numbered tags (`<b1>never</b1>`) an answer must return intact; an answer that
 * does not is rebuilt from the stretch's plain translation and its formatted runs' own ([fallbackTexts]).
 * Letterless marks (footnote numbers, anchors) never reach an engine and go back after the text. Each
 * translated stretch is wrapped in `<span data-rk-src="N">`, N indexing [Rebuilt.originals].
 */
class TranslationSegments private constructor(
    /** The tagged units an engine is asked for: distinct, in reading order. */
    val texts: List<String>,
    private val runs: List<Run>,
    private val body: Element,
    private val source: Locale,
) {
    /**
     * The chapter with every stretch whose units [translations] answers translated; one gap keeps a stretch whole. A
     * stretch answered with its own words, its spacing or formatting aside, is left as it was, unmarked, since it has
     * no other original to show.
     */
    fun rebuild(translations: Map<String, String>, targetLanguage: String): Rebuilt {
        val spaced = isSpaced(targetLanguage)
        val originals = mutableListOf<String>()
        var untranslated = 0
        var translated = 0
        var hasTranslation = false
        runs.forEach { run ->
            val built = run.pieces.mapNotNull { built(it, run.tags, translations, spaced) }
            if (built.size < run.pieces.size) {
                untranslated += run.text.length
                return@forEach
            }
            // By piece, since pieces are joined by the reading language's rule and not as the original had them
            val sameWords = run.pieces.zip(built).all { (piece, nodes) -> wordsOf(plainOf(piece)) == wordsOf(nodes) }
            if (sameWords) return@forEach
            val isMarksAlone = run.pieces.zip(built).all { (piece, nodes) ->
                SoundMarks.answerTo(piece, targetLanguage)?.let { wordsOf(plainOf(it)) } == wordsOf(nodes)
            }
            if (!isMarksAlone) {
                hasTranslation = true
                translated += run.text.length
            }
            val joined = built.flatMapIndexed { i, nodes ->
                if (i == 0) nodes else listOf(TextNode(if (spaced) " " else "")) + nodes
            }
            val mark = Element("span").attr(SOURCE_ATTR, originals.size.toString())
            joined.forEach(mark::appendChild)
            originals += run.original
            run.replace(mark)
        }
        val length = runs.filter { it.pieces.isNotEmpty() }.sumOf { it.text.length }
        val isMostlyTranslated = hasTranslation && untranslated * 2 < length
        // Speech of dots alone, which is never sent, reads as the lines around it do
        if (isMostlyTranslated) {
            runs.filter { it.pieces.isEmpty() }
                .forEach { run -> run.respell { SpeechMarks.wordless(it, source.toLanguageTag(), targetLanguage) } }
        }
        return Rebuilt(body.html(), originals, isMostlyTranslated, hasTranslation, isBarely = translated * 10 < length)
    }

    /**
     * [html] with each translated stretch marked; `data-rk-src="N"` names [originals]`[N]`, its markup before.
     * [hasTranslation] where any reads in other words than its own, [SoundMarks] read as their punctuation aside, and
     * [isMostlyTranslated] while the stretches left unanswered are under half its text too, and [isBarely]
     * while those that do are under a tenth of it, as another chapter's stock lines are.
     */
    data class Rebuilt(
        val html: String,
        val originals: List<String>,
        val isMostlyTranslated: Boolean,
        val hasTranslation: Boolean,
        val isBarely: Boolean,
    )

    companion object {
        /**
         * [translated] with each translated stretch put after its original, in the same block, the translation marked
         * by [TRANSLATION_CLASS] and the original by [originalClass] when given: export's Both and the reader's
         * bilingual view. `data-rk-src="N"` names [originals]`[N]`, as [rebuild] marks them.
         */
        fun withOriginals(translated: String, originals: List<String>, originalClass: String? = null): String {
            val body = Jsoup.parseBodyFragment(translated).apply { outputSettings().prettyPrint(false) }.body()
            body.select("span[$SOURCE_ATTR]").forEach { span ->
                val original = originals.getOrNull(span.attr(SOURCE_ATTR).toIntOrNull() ?: -1) ?: return@forEach
                val shown = originalClass?.let { Element("span").addClass(it).html(original).outerHtml() } ?: original
                span.addClass(TRANSLATION_CLASS).before(shown).before("<br>")
            }
            return body.html()
        }

        const val TRANSLATION_CLASS = "rk-translation"

        /** Marks an original the reader shows above its translation, which read aloud skips. */
        const val ORIGINAL_CLASS = "rk-original"

        /** Long enough for any real paragraph); a wall of text is cut at sentences below it. */
        const val MAX_PIECE = 1_000

        /** Raised when what a unit's text or its rebuild means changes, so cached answers are not reused. */
        const val VERSION = 1

        const val SOURCE_ATTR = "data-rk-src"

        private val letter = Regex("\\p{L}")
        private val space = Regex("\\s+")
        private val blankLine = Regex("\\n\\s*\\n")

        // Unlike [space], a non-breaking or wide space too
        private val anySpace = Regex("[\\s\\p{Z}]+")
        private val edges = setOf("br", "img", "hr")
        private val untouched = setOf("style", "script", "pre", "textarea", "code", "noscript")
        private val UNSPACED = setOf("ja", "zh", "th", "lo", "km", "my")

        /** Whether [language] separates words with spaces, so a word's edges can be matched. */
        fun isSpaced(language: String): Boolean = language.substringBefore('-') !in UNSPACED

        fun ofHtml(markup: String, source: Locale): TranslationSegments {
            val doc = Jsoup.parseBodyFragment(markup)
            doc.outputSettings().prettyPrint(false)
            splitBlankLines(doc.body())
            val runs = mutableListOf<Run>()
            collect(doc.body(), runs)
            runs.forEach { run ->
                run.pieces = if (letter.containsMatchIn(plainOf(run.text))) piecesOf(run.text, source) else emptyList()
            }
            return TranslationSegments(runs.flatMap(Run::pieces).distinct(), runs, doc.body(), source)
        }

        /** [text] as a segment's text is written: each run of whitespace one space, the ends trimmed. */
        fun lineOf(text: String): String = text.replace(space, " ").trim()

        // [text] as its words are compared, whatever its spacing
        private fun wordsOf(text: String) = text.replace(anySpace, " ").trim()

        private fun wordsOf(nodes: List<Node>) = wordsOf(
            nodes.joinToString("") { if (it is TextNode) it.wholeText else (it as Element).wholeText() },
        )

        /** Whether [answer] answers [text] at all: a blank answer to words would erase them and stay cached. */
        fun answers(text: String, answer: String): Boolean = answer.isNotBlank() || !letter.containsMatchIn(text)

        /**
         * Whether [answer] is usable for [unit]: some text once its tags are stripped, where the unit has letters, and
         * [unit]'s tags each once, closed and properly nested. The one rule the writer, the read-back, the rebuild and
         * the finished check share, so a chapter is never recorded translated while it shows an empty answer.
         */
        fun accepts(unit: String, answer: String): Boolean {
            if (!answers(plainOf(unit), plainOf(answer))) return false
            val wanted = tag.findAll(unit)
                .filter { it.groupValues[1].isEmpty() }
                .map { it.groupValues[2] }
                .toSet()
            val open = ArrayDeque<String>()
            val seen = mutableSetOf<String>()
            for (m in tag.findAll(answer)) {
                val name = m.groupValues[2]
                if (m.groupValues[1].isEmpty()) {
                    if (name !in wanted || !seen.add(name)) return false
                    open.addLast(name)
                } else if (open.removeLastOrNull() != name) {
                    return false
                }
            }
            return open.isEmpty() && seen == wanted
        }

        /** What a unit whose tags did not come back is sent as instead: its plain text, then each formatted run's. */
        fun fallbackTexts(unit: String): List<String> =
            (listOf(plainOf(unit)) + tagSpans(unit).map { plainOf(unit.substring(it.inner)) })
                .filter { letter.containsMatchIn(it) }
                .distinct()

        fun plainOf(unit: String): String = unit.replace(tag, "")

        private fun built(
            piece: String,
            tags: List<Element>,
            translations: Map<String, String>,
            spaced: Boolean,
        ): List<Node>? {
            translations[piece]?.takeIf { accepts(piece, it) }?.let { return tagged(oneParagraph(it), tags) }
            val plain = translations[plainOf(piece)]?.takeIf { accepts(plainOf(piece), it) } ?: return null
            return matched(piece, oneParagraph(plain), tags, translations, spaced)
        }

        /** [answer] with no blank line in it, which a chapter with no tags of its own would be cut into paragraphs at. */
        private fun oneParagraph(answer: String) = answer.replace(blankLine, " ")

        /** [answer]'s tags turned back into copies of the elements they stand for. */
        private fun tagged(answer: String, tags: List<Element>): List<Node> {
            val root = Element("root")
            var at = root
            var from = 0
            for (m in tag.findAll(answer)) {
                if (m.range.first > from) at.appendChild(TextNode(answer.substring(from, m.range.first)))
                at = if (m.groupValues[1].isEmpty()) {
                    tags[m.groupValues[3].toInt() - 1].shallowClone().also(at::appendChild)
                } else {
                    at.parent() as Element
                }
                from = m.range.last + 1
            }
            if (from < answer.length) at.appendChild(TextNode(answer.substring(from)))
            return root.childNodes().toList().onEach(Node::remove)
        }

        /**
         * [plain] with each formatted run of [piece] wrapped in its element where the run's own translation occurs once
         * in it (case and edge punctuation aside, at word edges in a spaced script) and inside its parent's match.
         * A run found twice, or not at all, keeps its words and loses its formatting.
         */
        private fun matched(
            piece: String,
            plain: String,
            tags: List<Element>,
            translations: Map<String, String>,
            spaced: Boolean,
        ): List<Node> {
            val found = mutableMapOf<Int, IntRange>()
            val spans = tagSpans(piece)
            val parentOf = spans.associate { it.number to it.parent }
            spans.forEach { span ->
                val ancestors = generateSequence(span.parent) { parentOf[it] }.toSet()
                val run = translations[plainOf(piece.substring(span.inner))]
                    ?.trim { !it.isLetterOrDigit() }
                    ?: return@forEach
                if (run.isEmpty()) return@forEach
                val edge = if (spaced) "(?<![\\p{L}\\p{N}])" to "(?![\\p{L}\\p{N}])" else "" to ""
                val hits = Regex(edge.first + Regex.escape(run) + edge.second, RegexOption.IGNORE_CASE)
                    .findAll(plain)
                    .toList()
                val hit = hits.singleOrNull()?.range ?: return@forEach
                val parent = span.parent?.let { found[it] ?: return@forEach }
                if (parent != null && (hit.first < parent.first || hit.last > parent.last)) return@forEach
                val overlaps = found.any { (other, range) ->
                    other !in ancestors && range.first <= hit.last && hit.first <= range.last
                }
                if (overlaps) {
                    return@forEach
                }
                found[span.number] = hit
            }
            return wrap(plain, 0, plain.length, found.entries.sortedBy { it.value.first }, tags)
        }

        private fun wrap(
            text: String,
            from: Int,
            to: Int,
            ranges: List<Map.Entry<Int, IntRange>>,
            tags: List<Element>,
        ): List<Node> {
            val out = mutableListOf<Node>()
            var at = from
            var i = 0
            while (i < ranges.size) {
                val (number, range) = ranges[i]
                val inside = ranges.drop(i + 1).takeWhile { it.value.last <= range.last }
                if (range.first > at) out.add(TextNode(text.substring(at, range.first)))
                val element = tags[number - 1].shallowClone()
                wrap(text, range.first, range.last + 1, inside, tags).forEach(element::appendChild)
                out.add(element)
                at = range.last + 1
                i += 1 + inside.size
            }
            if (to > at) out.add(TextNode(text.substring(at, to)))
            return out
        }

        /** A tag in a unit: its [number], the tag enclosing it if any, and the offsets of what it wraps. */
        private class TagSpan(val number: Int, val parent: Int?, val inner: IntRange)

        private fun tagSpans(unit: String): List<TagSpan> {
            val out = mutableListOf<TagSpan>()
            val open = ArrayDeque<Pair<Int, Int>>()
            for (m in tag.findAll(unit)) {
                val number = m.groupValues[3].toInt()
                if (m.groupValues[1].isEmpty()) {
                    open.addLast(number to m.range.last + 1)
                } else {
                    val (opened, start) = open.removeLastOrNull() ?: continue
                    out += TagSpan(opened, open.lastOrNull()?.first, start until m.range.first)
                }
            }
            return out.sortedBy { it.inner.first }
        }

        /** [text] cut at sentence ends no tag spans, in groups under [MAX_PIECE]; a longer tagged run goes whole. */
        private fun piecesOf(text: String, source: Locale): List<String> {
            if (text.length <= MAX_PIECE) return listOf(text)
            val open = IntArray(text.length + 1)
            var depth = 0
            var next = 0
            for (m in tag.findAll(text)) {
                for (i in next..m.range.first) open[i] = depth
                depth += if (m.groupValues[1].isEmpty()) 1 else -1
                next = m.range.first + 1
            }
            for (i in next..text.length) open[i] = depth
            val out = mutableListOf<String>()
            var start = 0
            var cut = 0
            for ((_, to) in TextSegments.sentences(text, 0, text.length, source)) {
                if (open[to] != 0) continue
                if (to - start > MAX_PIECE && cut > start) {
                    out += text.substring(start, cut).trim()
                    start = cut
                }
                cut = to
            }
            out += text.substring(start).trim()
            return out.filter { it.isNotEmpty() }
        }

        private fun splitKeeping(text: String, separator: Regex): List<String> {
            val out = mutableListOf<String>()
            var from = 0
            for (m in separator.findAll(text)) {
                if (m.range.first > from) out += text.substring(from, m.range.first)
                out += m.value
                from = m.range.last + 1
            }
            if (from < text.length) out += text.substring(from)
            return out
        }

        /** Only a blank line ends a paragraph inside text, as in a chapter with no tags; one newline is a space. */
        private fun splitBlankLines(root: Element) {
            root.textNodes().filter { blankLine.containsMatchIn(it.wholeText) }.forEach { node ->
                splitKeeping(node.wholeText, blankLine).forEach { node.before(TextNode(it)) }
                node.remove()
            }
            root.children().filterNot { it.normalName() in untouched }.forEach(::splitBlankLines)
        }

        private fun collect(parent: Element, into: MutableList<Run>) {
            val run = mutableListOf<Node>()
            fun close() {
                if (run.isNotEmpty()) into.add(Run(run.toList()))
                run.clear()
            }
            for (child in parent.childNodes()) {
                when {
                    child is TextNode && child.isBlank && blankLine.containsMatchIn(child.wholeText) -> close()
                    child is TextNode -> run.add(child)
                    child is Comment -> Unit
                    child !is Element -> close()
                    child.normalName() in untouched -> close()
                    // Itself included: a break, a picture or a block anywhere inside ends the stretch there.
                    child.select("*").any { it.isBlock || it.normalName() in edges } -> {
                        close()
                        collect(child, into)
                    }
                    else -> run.add(child)
                }
            }
            close()
        }

        private fun Element.isMark() = normalName() !in setOf("rt", "rp") && !letter.containsMatchIn(wholeText())

        private fun Element.isFormatting() =
            normalName() in TagMarkup.FORMATTING && (normalName() != "span" || hasAttr("style"))

        /** Marks in [this], outermost only, moved after the text. */
        private fun Node.marks(): List<Element> = when {
            this !is Element -> emptyList()
            isMark() -> listOf(this)
            else -> children().flatMap { it.marks() }
        }

        /** The text an engine sees, with each formatting element numbered into [tags]: no ruby readings, no marks. */
        private fun Node.tagged(into: StringBuilder, tags: MutableList<Element>) {
            when {
                // A tag written as text would be taken for one of ours, so a word joiner breaks it, unseen
                this is TextNode -> into.append(
                    wholeText.replace(tag) {
                        "<" + TagMarkup.WORD_JOINER + it.value.drop(1)
                    },
                )
                this !is Element || isMark() || normalName() in setOf("rt", "rp") -> Unit
                isFormatting() -> {
                    tags.add(this)
                    val name = normalName() + tags.size
                    into.append('<').append(name).append('>')
                    childNodes().forEach { it.tagged(into, tags) }
                    into.append("</").append(name).append('>')
                }
                else -> childNodes().forEach { it.tagged(into, tags) }
            }
        }

        private class Run(val nodes: List<Node>) {
            private val prose = nodes.filterNot { it is Element && it.isMark() }

            /** The one element wrapping the whole stretch, kept as it is and not sent as a tag. */
            private val wrapper = (prose.singleOrNull { it is Element } as Element?)?.takeIf { wrapper ->
                wrapper.normalName() != "ruby" && prose.all { it === wrapper || (it as TextNode).isBlank }
            }

            val tags = mutableListOf<Element>()
            val text = StringBuilder().also { out ->
                (wrapper?.childNodes() ?: nodes).forEach { it.tagged(out, tags) }
            }.toString().let(::lineOf)

            // Without its wrapper, which stays around the translation: a link put back inside itself breaks in two
            val original = (wrapper?.childNodes() ?: nodes).joinToString("") { it.outerHtml() }
            var pieces: List<String> = emptyList()

            fun replace(translation: Element) {
                if (wrapper != null) {
                    val marks = wrapper.marks()
                    wrapper.empty().appendChild(translation)
                    marks.forEach(wrapper::appendChild)
                    return
                }
                val marks = prose.flatMap { it.marks() }
                val lead = prose.first().leadingSpace()
                val trail = prose.last().trailingSpace()
                val first = prose.first()
                if (lead.isNotEmpty()) first.before(TextNode(lead))
                first.before(translation)
                marks.forEach(first::before)
                if (trail.isNotEmpty()) first.before(TextNode(trail))
                prose.forEach(Node::remove)
            }

            /** Its one text changed by [change] where it stands; as it was where it has several, round a footnote or a tag. */
            fun respell(change: (String) -> String) {
                val text = nodes.flatMap { it.texts() }.filterNot { it.wholeText.isBlank() }.singleOrNull() ?: return
                val line = text.wholeText.trim()
                text.text(text.wholeText.replace(line, change(line)))
            }

            private fun Node.texts(): List<TextNode> =
                if (this is TextNode) listOf(this) else childNodes().flatMap { it.texts() }

            private fun Node.leadingSpace() = (this as? TextNode)?.wholeText?.takeWhile(Char::isWhitespace).orEmpty()

            private fun Node.trailingSpace() =
                (this as? TextNode)?.wholeText?.takeLastWhile(Char::isWhitespace).orEmpty()
        }
    }
}
