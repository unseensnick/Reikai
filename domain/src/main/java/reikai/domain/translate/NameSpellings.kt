package reikai.domain.translate

/**
 * How one member of a merged series shows the names other members spell another way ([groupSpellings]): the group's
 * [names], none where nothing is to be respelled, and [listed], the spelling a request lists for each name this member
 * learned otherwise, by original term. Only ever applied to what is shown or listed, never stored.
 */
data class NameSpellings(
    val names: List<SpelledName> = emptyList(),
    val listed: Map<String, String> = emptyMap(),
) {
    val isEmpty: Boolean get() = names.isEmpty()

    /**
     * What to put for each spelling in a translation whose original has the terms as often as [counts] says
     * ([TermCounts]), empty where nothing changes. Only a name the original has is respelled, as its spelling may be a
     * word or another name anywhere else. One that stays is given as itself, so a shorter name is not changed inside it.
     */
    fun swapsFor(counts: Map<String, Int>): Map<String, NameSwap> {
        val held = names.filter { it.source in counts }
        val named = held.flatMap { it.spellings }.distinct().associateWith { held.namedBy(it) }
        val meant = named.mapValues { (spelling, names) -> names.mapTo(HashSet()) { it.shownFor(spelling) } }
        val swaps = named.mapValues { (spelling, names) ->
            NameSwap(meant.getValue(spelling).singleOrNull() ?: spelling, names.sumOf { counts.getValue(it.source) })
        }
        val changes = swaps.filter { (spelling, swap) -> spelling != swap.shown }.values
        // One left standing for two names would read as a third respelled as it
        return swaps.takeIf { changes.isNotEmpty() && changes.none { meant.getValue(it.shown).size > 1 } }.orEmpty()
    }

    /** [term] as a request lists it: a learned name in the preferred spelling, the user's own as it is. */
    fun listed(term: GlossaryTerm): GlossaryTerm =
        if (term.isUsers) term else listed[term.source]?.let { term.copy(target = it) } ?: term
}

/**
 * A spelling as it is [shown] in a text that has it at most [times] times. In one that has it more often, some are a
 * word or a name nobody learned, and nothing tells which.
 */
data class NameSwap(val shown: String, val times: Int)

/**
 * The name of one original term, [source], in a merged series: every spelling its members give it, the [preferred] one
 * among them, null where each stays as it is, and this member's [own], null where it does not know the name.
 */
data class SpelledName(val source: String, val spellings: Set<String>, val preferred: String?, val own: String?)

// The names [spelling] may stand for among those an original has. This member's own word for one of them is not its word
// for another it spells otherwise
private fun List<SpelledName>.namedBy(spelling: String): List<SpelledName> {
    val spelled = filter { spelling in it.spellings }
    return spelled.filter { it.own == null || it.own == spelling }.ifEmpty { spelled }
}

// The preferred spelling where it has the shape of [spelling], which the text round it was written for: a surname, a
// title, an article or an honorific more or less would double one there or lose it
private fun SpelledName.shownFor(spelling: String): String {
    val own = spelling.split(SPACES)
    val its = preferred?.split(SPACES)
    val isAlike = own.size == its?.size && own.zip(its).none { (a, b) -> a.isPartAdded(b) || b.isPartAdded(a) }
    return preferred?.takeIf { isAlike } ?: spelling
}

// Whether this is [word] with a part added ("Tanaka-san", "田中さん"), where a letter more ("Leon", "Leo") is a spelling
private fun String.isPartAdded(word: String) = length > word.length &&
    (
        (startsWith(word, ignoreCase = true) && !this[word.length].isAlphabetic()) ||
            (endsWith(word, ignoreCase = true) && !this[length - word.length - 1].isAlphabetic())
        )

private val SPACES = Regex("\\s+")

/**
 * The names of a merged series' [members], best ranked first (`trunkOrder`), by member. Entries of one original term are
 * one name, spelled as the first member's own entry of the user's has it, else as the first member's that knows it. Two
 * names a member tells apart are left alone where both would take one spelling, unless some member gives it to both.
 */
fun <K> groupSpellings(members: List<Pair<K, List<GlossaryTerm>>>): Map<K, NameSpellings> {
    val known = members.map { (_, terms) ->
        // As a request takes them: not a name the user keeps out of translations
        terms.filter {
            it.source.length >= GlossaryTerm.MIN_SOURCE && it.target.isNotBlank() && it.appliesTo(GlossaryUses.SWAP)
        }
    }
    val glossaries = known.map { terms -> terms.associate { it.source to it.target.trim() } }
    val preferred = known.flatten().groupBy { it.source }
        .mapValues { (_, own) -> (own.firstOrNull { it.isUsers } ?: own.first()).target.trim() }

    fun isShared(source: String, target: String) = preferred.any { (other, its) ->
        its == target && glossaries.any { it.tellsApart(source, other) } &&
            glossaries.none { it[source] == target && it[other] == target }
    }
    val settled = preferred.filterNot { (source, target) -> isShared(source, target) }
    val spellings = preferred.mapValues { (source, _) ->
        glossaries.mapNotNullTo(LinkedHashSet()) { it[source] }
    }
    val respells = settled.keys.any { spellings.getValue(it).size > 1 }
    return members.mapIndexed { i, (member, _) ->
        val own = glossaries[i]
        val names = spellings.map { (source, its) ->
            SpelledName(source, its, settled[source], own[source])
        }
        member to NameSpellings(
            names.takeIf { respells }.orEmpty(),
            // Not in a spelling this member gives another name, or nothing would tell its later answers from its earlier
            settled.filter { (source, target) ->
                own[source].let { it != null && it != target } &&
                    own.none { (other, spelling) -> spelling == target && preferred[other] != target }
            },
        )
    }.toMap()
}

private fun Map<String, String>.tellsApart(one: String, other: String) =
    one in this && other in this && getValue(one) != getValue(other)
