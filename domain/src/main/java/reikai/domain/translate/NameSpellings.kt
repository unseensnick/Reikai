package reikai.domain.translate

/**
 * [own], the names of one of a merged series' [members] (each one's names, best ranked first by `trunkOrder`, [own]
 * among them), as its requests list them: a learned name in the spelling the group prefers, the user's own as it is.
 * That spelling is the first member's entry of the user's, else the first member's that knows the original term. Two
 * names a member tells apart keep their own where both would take one spelling, unless some member gives it to both.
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
    return own.map { term -> if (term.isUsers) term else listed[term.source]?.let { term.copy(target = it) } ?: term }
}

// As a request takes them: not a name the user keeps out of translations
private fun usable(terms: List<GlossaryTerm>) = terms.filter {
    it.source.length >= GlossaryTerm.MIN_SOURCE && it.target.isNotBlank() && it.appliesTo(GlossaryUses.SWAP)
}

private fun Map<String, String>.tellsApart(one: String, other: String) =
    one in this && other in this && getValue(one) != getValue(other)
