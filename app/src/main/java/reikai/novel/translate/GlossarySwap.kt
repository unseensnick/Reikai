package reikai.novel.translate

import reikai.domain.translate.GlossaryTerm

/**
 * A glossary applied to a unit for every engine alike: each of the user's own terms (two characters at least,
 * longest first, at word edges in a spaced source script) is swapped for its chosen spelling before the unit goes
 * out, outside the kernel's tags. A learned name is only ever listed to an AI engine, since it is the model's guess
 * and stays out of the cache key. An engine may change a spelling's case, so [restore] puts each spelling back
 * exactly, only in a unit where it was swapped in and no more times than it was.
 */
class GlossarySwap private constructor(val text: String, private val swapped: Map<String, Int>) {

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
        private val tag = Regex("</?[a-z]+\\d+>")

        fun of(unit: String, terms: List<GlossaryTerm>, spacedSource: Boolean): GlossarySwap {
            val usable = terms.filter {
                it.isUsers && it.source.length >= GlossaryTerm.MIN_SOURCE && it.source in unit
            }.sortedByDescending { it.source.length }
            if (usable.isEmpty()) return GlossarySwap(unit, emptyMap())
            val counts = mutableMapOf<String, Int>()
            val pattern = Regex(usable.joinToString("|") { edged(it.source, spacedSource) })
            val byTerm = usable.associate { it.source to it.target }
            val out = StringBuilder()
            var from = 0
            // Tags pass through untouched; only the text between them is swapped
            for (m in tag.findAll(unit) + sequenceOf(null)) {
                val end = m?.range?.first ?: unit.length
                out.append(
                    pattern.replace(unit.substring(from, end)) { hit ->
                        val target = byTerm.getValue(hit.value)
                        counts[target] = counts.getOrDefault(target, 0) + 1
                        target
                    },
                )
                if (m != null) out.append(m.value)
                from = m?.let { it.range.last + 1 } ?: unit.length
            }
            return GlossarySwap(out.toString(), counts)
        }

        /**
         * The terms a batch's [texts] hold, as an AI engine's prompt lists them, learned names included: a particle or
         * an inflection attached to a name defeats the swap, and only what occurs is listed, to keep the prompt short.
         */
        fun listed(texts: List<String>, terms: List<GlossaryTerm>): List<Pair<String, String>> =
            terms.filter { term -> term.source.length >= GlossaryTerm.MIN_SOURCE && texts.any { term.source in it } }
                .map { it.source to it.target }

        /** The user's own terms [unit] holds, as the part of its cache key a glossary change misses by. */
        fun keyPart(unit: String, terms: List<GlossaryTerm>): String =
            terms.filter { it.isUsers && it.source in unit }
                .sortedBy { it.source }
                .joinToString("\u0001") { it.source + "\u0002" + it.target }

        // At word edges in a spaced script, so a term is never matched inside a longer word
        private fun edged(literal: String, spaced: Boolean): String {
            val escaped = Regex.escape(literal)
            return if (spaced) "(?<![\\p{L}\\p{N}])$escaped(?![\\p{L}\\p{N}])" else escaped
        }
    }
}
