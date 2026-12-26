package reikai.translate

import org.jsoup.Jsoup
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.GlossaryUses
import reikai.domain.translate.appliesTo
import reikai.translate.engine.TagMarkup

/**
 * A glossary applied to a unit for every engine alike: each of the user's own terms (two characters at least,
 * longest first, at word edges in a spaced source script) is swapped for its chosen spelling before the unit goes
 * out, outside the kernel's tags. A learned name is only ever listed to an AI engine, since it is the model's guess
 * and stays out of the cache key. An engine may change a spelling's case, so [restore] puts each spelling back
 * exactly, only in a unit where it was swapped in and no more times than it was.
 */
class GlossarySwap private constructor(
    val text: String,
    private val swapped: Map<String, Int>,
    private val used: Set<GlossaryTerm>,
) {

    /**
     * The user's terms swapped into [text], as the part of its cache key a glossary change misses by. Read off the swap
     * itself, so a term too short, inside a longer word, lost to a longer term or in a tag is never in it, and an edit
     * to such a term re-asks nothing.
     */
    val keyPart: String get() = encoded(used.toList())

    /** [spacedTarget] is the answer's script: there a spelling is matched at its word edges, never inside a word. */
    fun restore(
        answer: String,
        spacedTarget: Boolean,
    ): String = swapped.entries.fold(answer) { text, (spelling, count) ->
        var left = count
        Regex(edged(spelling, spacedTarget), RegexOption.IGNORE_CASE).replace(text) { m ->
            if (m.value != spelling && left > 0) {
                left--
                spelling
            } else {
                if (m.value == spelling) left--
                m.value
            }
        }
    }

    companion object {
        fun of(unit: String, terms: List<GlossaryTerm>, spacedSource: Boolean): GlossarySwap {
            val usable = terms.filter {
                it.isUsers && it.source.length >= GlossaryTerm.MIN_SOURCE && it.source in unit
            }.sortedByDescending { it.source.length }
            if (usable.isEmpty()) return GlossarySwap(unit, emptyMap(), emptySet())
            val counts = mutableMapOf<String, Int>()
            val used = mutableSetOf<GlossaryTerm>()
            val pattern = Regex(usable.joinToString("|") { edged(it.source, spacedSource) })
            val byTerm = usable.associateBy { it.source }
            val swapped = TagMarkup.mapText(unit) { text ->
                pattern.replace(text) { hit ->
                    val term = byTerm.getValue(hit.value)
                    counts[term.target] = counts.getOrDefault(term.target, 0) + 1
                    used += term
                    term.target
                }
            }
            return GlossarySwap(swapped, counts, used)
        }

        /**
         * [unit], already in the reading language, with each of the user's own names that applies to such text
         * respelled as chosen ("Reon" as "Leon"), at word edges in a [spaced] script, outside the kernel's tags.
         */
        fun respell(unit: String, terms: List<GlossaryTerm>, spaced: Boolean): String =
            of(unit, terms.filter { it.appliesTo(GlossaryUses.SHOWN) }, spaced).text

        /**
         * [unit] with each spelling of [swaps] put as the other, longest first, at word edges outside the kernel's tags.
         * One that a tag splits, that begins a contraction ("Don't") or ends a stutter ("L-Leon") is left alone.
         */
        fun renamed(unit: String, swaps: Map<String, String>): String {
            val names = swaps.keys.filter { it.length >= GlossaryTerm.MIN_SOURCE }.sortedByDescending { it.length }
            if (names.isEmpty()) return unit
            // Matched as it reads, tags aside, or a name across one would be met as the shorter name inside it
            val tags = TagMarkup.tag.findAll(unit).map { it.range }.toList()
            val at = unit.indices.filter { i -> tags.none { i in it } }
            val plain = String(CharArray(at.size) { unit[at[it]] })
            val pattern = names.joinToString("|") { name ->
                "(" + atEdges(name.split(SPACE).joinToString(SPACE.pattern) { Regex.escape(it) }, spaced = true) + ")"
            }
            val out = StringBuilder()
            var from = 0
            Regex(pattern).findAll(plain).forEach { hit ->
                val name = names[hit.groups.drop(1).indexOfFirst { it != null }]
                val (start, end) = at[hit.range.first] to at[hit.range.last] + 1
                val isSplit = end - start != hit.value.length
                if (swaps[name] == name || isSplit || isPartOfWord(name, plain, hit.range)) return@forEach
                out.append(unit, from, start).append(swaps[name])
                from = end
            }
            return out.append(unit, from, unit.length).toString()
        }

        // Whether [name] at [range] begins a contraction, a possessive aside, or ends a stutter
        private fun isPartOfWord(name: String, text: String, range: IntRange): Boolean {
            if (CONTRACTED.matchesAt(text, range.last + 1)) return true
            if (text.getOrNull(range.first - 1) != '-') return false
            val stutter = text.substring(0, range.first - 1).takeLastWhile(Char::isLetter)
            return stutter.isNotEmpty() && stutter.length < name.length && name.startsWith(stutter, ignoreCase = true)
        }

        private val CONTRACTED = Regex("['\u2019](?!s(?!\\p{L}))\\p{L}")
        private val SPACE = Regex("[\\s\\p{Z}]+")

        /**
         * [html] with [respell] applied to each of its text nodes in place, so its markup (ruby, notes, spacing) is
         * left exactly as it was; a name split across two tags is not matched.
         */
        fun respellHtml(html: String, terms: List<GlossaryTerm>, spaced: Boolean): String {
            if (terms.none { it.source in html }) return html
            val doc = Jsoup.parseBodyFragment(html).apply { outputSettings().prettyPrint(false) }
            var changed = false
            doc.body().allElements.flatMap { it.textNodes() }.forEach { node ->
                val respelled = respell(node.wholeText, terms, spaced)
                if (respelled != node.wholeText) {
                    node.text(respelled)
                    changed = true
                }
            }
            return if (changed) doc.body().html() else html
        }

        /**
         * The terms a batch's [texts] hold, as an AI engine's prompt lists them, learned names included: a particle or
         * an inflection attached to a name defeats the swap, and only what occurs is listed, to keep the prompt short.
         */
        fun listed(texts: List<String>, terms: List<GlossaryTerm>): List<Pair<String, String>> =
            terms.filter { term -> term.source.length >= GlossaryTerm.MIN_SOURCE && texts.any { term.source in it } }
                .map { it.source to it.target }

        /**
         * The user's own terms [of] would swap in [unit] by the rule answers were keyed with before keys were made from
         * what is sent, which met a term inside a longer one; only to find those answers again.
         */
        fun legacyKeyPart(unit: String, terms: List<GlossaryTerm>, spacedSource: Boolean): String = encoded(
            terms.filter {
                it.isUsers && it.source.length >= GlossaryTerm.MIN_SOURCE && it.source in unit &&
                    Regex(edged(it.source, spacedSource)).containsMatchIn(unit)
            },
        )

        /** [terms] as a key part, the one encoding a unit's and a page's keys share. */
        fun encoded(terms: List<GlossaryTerm>): String =
            terms.sortedBy { it.source }.joinToString("\u0001") { it.source + "\u0002" + it.target }

        // At word edges in a spaced script, so a term is never matched inside a longer word
        private fun edged(literal: String, spaced: Boolean) = atEdges(Regex.escape(literal), spaced)

        private fun atEdges(pattern: String, spaced: Boolean) =
            if (spaced) "(?<![\\p{L}\\p{N}])$pattern(?![\\p{L}\\p{N}])" else pattern
    }
}
