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
     * What to put for each spelling in a translation whose original [holds] some of the terms, empty where nothing
     * changes. Only a name the original holds is respelled, as its spelling may be a word or another name anywhere else.
     * One that stays is given as itself, so a shorter name is not changed inside it.
     */
    fun swapsFor(holds: (term: String) -> Boolean): Map<String, String> {
        val held = names.filter { holds(it.source) }
        val meant = held.flatMap { it.spellings }.distinct().associateWith { held.meantBy(it) }
        val swaps = meant.mapValues { (spelling, preferred) -> preferred.singleOrNull() ?: spelling }
        val changes = swaps.filter { (spelling, preferred) -> spelling != preferred }.values
        // One left standing for two names would read as a third respelled as it
        return swaps.takeIf { changes.isNotEmpty() && changes.none { meant.getValue(it).size > 1 } }.orEmpty()
    }

    /** [term] as a request lists it: a learned name in the preferred spelling, the user's own as it is. */
    fun listed(term: GlossaryTerm): GlossaryTerm =
        if (term.isUsers) term else listed[term.source]?.let { term.copy(target = it) } ?: term
}

/**
 * The name of one original term, [source], in a merged series: every spelling its members give it, the [preferred] one
 * among them, null where each stays as it is, and this member's [own], null where it does not know the name.
 */
data class SpelledName(val source: String, val spellings: Set<String>, val preferred: String?, val own: String?)

// The preferred spellings [spelling] may stand for among the names an original holds, itself where it is the preferred
// one with a word more or less ("Mr. Tanaka"), which would double one beside it. This member's own word for one of them
// is not its word for another it spells otherwise
private fun List<SpelledName>.meantBy(spelling: String): Set<String> {
    val spelled = filter { spelling in it.spellings }
    return spelled.filter { it.own == null || it.own == spelling }.ifEmpty { spelled }
        .mapTo(HashSet()) { name ->
            name.preferred?.takeUnless { it.isPartOf(spelling) || spelling.isPartOf(it) }
                ?: spelling
        }
}

private fun String.isPartOf(other: String) = " $other ".contains(" $this ", ignoreCase = true)

// Less its article, which the text round it has already where it needs one
private fun String.asShown() = trim().let { if (it.startsWith("the ", ignoreCase = true)) it.drop(4) else it }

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
        glossaries.mapNotNullTo(LinkedHashSet()) { it[source]?.asShown() }
    }
    val respells = settled.keys.any { spellings.getValue(it).size > 1 }
    return members.mapIndexed { i, (member, _) ->
        val own = glossaries[i]
        val names = spellings.map { (source, its) ->
            SpelledName(source, its, settled[source]?.asShown(), own[source]?.asShown())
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
