package reikai.domain.translate

/**
 * [own], the names of one of a merged series' [members] (each one's names, best ranked first by `trunkOrder`, [own]
 * among them), as its requests list them: a learned name as the first member with the user's own entry of it spells it,
 * else as the first that knows it, and the user's own as it is. Two names a member tells apart keep their own where
 * both would take one spelling. Then the names [own] holds in no form, as learned ones by their original term, so a new
 * order of the members moves none, but none in a spelling listed for another name.
 */
fun listedNames(own: List<GlossaryTerm>, members: List<List<GlossaryTerm>>): List<GlossaryTerm> {
    val known = members.map(::usable)
    val glossaries = known.map { terms -> terms.associate { it.source to it.target.trim() } }
    val preferred = known.flatten().groupBy { it.source }
        .mapValues { (_, entries) -> (entries.firstOrNull { it.isUsers } ?: entries.first()).target.trim() }
    val mine = usable(own).associate { it.source to it.target.trim() }

    fun isShared(source: String, target: String) = preferred.any { (other, its) ->
        its == target && glossaries.any { it.tellsApart(source, other) } &&
            glossaries.none { it[source] == target && it[other] == target }
    }
    // Not in a spelling this member gives another name, or nothing would tell its later answers from its earlier
    val listed = preferred.filterNot { (source, target) ->
        isShared(source, target) || mine.any { (other, its) -> its == target && preferred[other] != target }
    }
    val mineListed =
        own.map { term -> if (term.isUsers) term else listed[term.source]?.let { term.copy(target = it) } ?: term }
    val others = (listed.keys - own.mapTo(HashSet()) { it.source }).sorted()
        .map { GlossaryTerm(it, listed.getValue(it), learned = true) }
    val spelledAlike = (usable(mineListed) + others).groupBy { it.target.trim() }
    return mineListed + others.filter { (source, target) ->
        spelledAlike.getValue(target).all { (other) ->
            other == source || glossaries.any { it[source] == target && it[other] == target }
        }
    }
}

// As a request takes them: not a name the user keeps out of translations
private fun usable(terms: List<GlossaryTerm>) = terms.filter {
    it.source.length >= GlossaryTerm.MIN_SOURCE && it.target.isNotBlank() && it.appliesTo(GlossaryUses.SWAP)
}

private fun Map<String, String>.tellsApart(one: String, other: String) =
    one in this && other in this && getValue(one) != getValue(other)
