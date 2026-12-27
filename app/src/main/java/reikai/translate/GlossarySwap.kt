package reikai.translate

import org.jsoup.Jsoup
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.GlossaryUses
import reikai.domain.translate.NameSwap
import reikai.domain.translate.appliesTo
import reikai.translate.engine.TagMarkup
import java.util.Locale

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
         * [unit], a translation into [to], with each spelling of [swaps] put as it is shown, longest first, outside the
         * kernel's tags, where [unit] shows that it is the name: a capital marks it as one, in a language and a text
         * whose other words have none ([marksName]), and all the spellings shown as one, that one and any in capitals
         * included, are met no more often than their names. Otherwise it is left throughout: a name in the engine's
         * spelling is a small flaw, a word made a name is a wrong translation. So is all of [unit] where another would
         * then be put as one left.
         */
        fun renamed(unit: String, swaps: Map<String, NameSwap>, to: String): String {
            val names = swaps.keys.filter { it.length >= GlossaryTerm.MIN_SOURCE }.sortedByDescending { it.length }
            if (names.isEmpty() || to.substringBefore('-') in NOUNS_IN_CAPITALS) return unit
            // Matched as it reads, tags aside, or a name across one would be met as the shorter name inside it
            val tags = TagMarkup.tag.findAll(unit).map { it.range }.toList()
            val at = unit.indices.filter { i -> tags.none { i in it } }
            val plain = String(CharArray(at.size) { unit[at[it]] })
            val locale = Locale.forLanguageTag(to)
            fun literal(name: String) = name.split(SPACE).joinToString(SPACE.pattern) { Regex.escape(it) }
            val pattern = names.joinToString("|") { name ->
                val forms = setOf(name, name.uppercase(locale)).joinToString("|", "(?:", ")", transform = ::literal)
                "(" + atEdges(forms, spaced = true) + NOT_CONTRACTED + ")"
            }
            val hits = Regex(pattern).findAll(plain).map { hit ->
                names[hit.groups.drop(1).indexOfFirst { it != null }] to hit.range
            }.toList()
            if (hits.isEmpty()) return unit
            val isWrittenLow = isWrittenLow(plain, hits.map { it.second })
            val left = hits.groupBy({ swaps.getValue(it.first) }, { it }).filter { (swap, its) ->
                its.size > swap.times || its.any { (name, range) ->
                    val isSplit = at[range.last] - at[range.first] != range.last - range.first
                    name != swap.shown && (isSplit || !isWrittenLow || !marksName(name, plain, range))
                }
            }.keys
            val put = hits.filter { (name) -> swaps.getValue(name).let { it !in left && it.shown != name } }
            val shown = put.mapTo(HashSet()) { swaps.getValue(it.first).shown }
            if (hits.any { (name) -> name in shown && swaps.getValue(name) in left }) return unit
            val out = StringBuilder()
            var from = 0
            put.forEach { (name, range) ->
                out.append(unit, from, at[range.first]).append(swaps.getValue(name).shown)
                from = at[range.last] + 1
            }
            return out.append(unit, from, unit.length).toString()
        }

        // Whether [name] at [range] has a capital only a name would: after a word or a comma, or on a later word of it.
        // One that opens a sentence or a quotation has one whatever it is, and one all in capitals may be a shout
        private fun marksName(name: String, text: String, range: IntRange): Boolean {
            val words = name.split(SPACE)
            if (!name.first().isUpperCase() || text.substring(range).split(SPACE) != words) return false
            return words.drop(1).any { it.first().isUpperCase() } || isMidSentence(text, range.first)
        }

        // Whether more words of [text] outside [names] begin low than with a capital, so it is no heading and no shout.
        // Neither the first word of a sentence nor one of a single letter ("I") tells
        private fun isWrittenLow(text: String, names: List<IntRange>): Boolean {
            val words = WORD.findAll(text).filter { word ->
                names.none { word.range.first <= it.last && it.first <= word.range.last }
            }
            val (low, others) = words.partition { it.value.first().isLowerCase() }
            return low.size > others.count { word ->
                word.value.first().isUpperCase() && word.value.takeWhile(Char::isLetter).length > 1 &&
                    isMidSentence(text, word.range.first)
            }
        }

        private fun isMidSentence(text: String, start: Int): Boolean {
            val before = (start - 1 downTo 0).firstOrNull { text[it] != ' ' && text[it] != '\u00a0' } ?: return false
            return text[before].isLetterOrDigit() || text[before] == ','
        }

        // Where every noun has a capital, one tells no name
        private val NOUNS_IN_CAPITALS = setOf("de", "lb")
        private const val NOT_CONTRACTED = "(?!['\u2019](?![sS](?!\\p{L}))\\p{L})"
        private val WORD = Regex("\\p{L}[\\p{L}\\p{M}'\u2019]*")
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
