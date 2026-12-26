package reikai.domain.translate

/**
 * How one member of a merged series shows the names other members spell another way ([groupSpellings]). [replaced] are
 * the spellings its texts hold, each to the one preferred; [kept] the names holding one of those that stay whole;
 * [listed] the spelling a request lists for each name it learned otherwise, by original term. Only ever applied to what
 * is shown or listed, never stored.
 */
data class NameSpellings(
    val replaced: Map<String, String> = emptyMap(),
    val kept: Set<String> = emptySet(),
    val listed: Map<String, String> = emptyMap(),
) {
    /**
     * [replaced] as the entries a swap applies to [text] in one pass, the [kept] names as themselves, so neither a longer
     * name nor a spelling just put in is changed. A one-word name [text] also holds in lower case ("rose") is left alone,
     * as its capital may only begin a sentence.
     */
    fun termsFor(text: String): List<GlossaryTerm> {
        val met = replaced.filter { (spelling, _) -> spelling in text && !isWordOf(spelling, text) }
        val swapped = withoutClashes(met) { it in replaced }
        if (swapped.isEmpty()) return emptyList()
        val whole = kept.filter { name -> name in text && swapped.keys.any { it in name } }
        return swapped.map { (spelling, preferred) -> GlossaryTerm(spelling, preferred) } +
            whole.map { GlossaryTerm(it, it) }
    }

    /** [term] as a request lists it: a learned name in the preferred spelling, the user's own as it is. */
    fun listed(term: GlossaryTerm): GlossaryTerm =
        if (term.isUsers) term else listed[term.source]?.let { term.copy(target = it) } ?: term
}

/**
 * The names of a merged series' [members], best ranked first (`trunkOrder`), by member. Entries of one original term are
 * one name, spelled as the first member's own entry of the user's has it, else as the first member's that knows it. A
 * member's spelling is left alone where it cannot be told what it means or what replacing it would make: it stands for
 * two names there, it is short or an ordinary word, or the preferred one already reads as another name there.
 */
fun <K> groupSpellings(members: List<Pair<K, List<GlossaryTerm>>>): Map<K, NameSpellings> {
    val glossaries = members.map { (_, terms) ->
        terms.filter { it.target.isNotBlank() }.associate { it.source to it.target.trim() }
    }
    val preferred = members.flatMap { it.second }.filter { it.target.isNotBlank() }.groupBy { it.source }
        .mapValues { (_, own) -> (own.firstOrNull { it.isUsers } ?: own.first()).target.trim() }
    val spellings = glossaries.flatMap { it.entries }.groupBy({ it.key }) { it.value }.mapValues { it.value.toSet() }
    return members.mapIndexed { i, (member, _) ->
        member to MemberNames(glossaries[i], glossaries, preferred, spellings).resolved()
    }.toMap()
}

/** [own], one member's spellings by original term, against its group's. */
private class MemberNames(
    private val own: Map<String, String>,
    private val group: List<Map<String, String>>,
    private val preferred: Map<String, String>,
    private val spellings: Map<String, Set<String>>,
) {
    private val sourcesOf = own.keys.groupBy(own::getValue)

    fun resolved(): NameSpellings {
        // The group's other spellings of a name too: a chapter answered while another member led holds that one's
        val met = own.keys.filterNot(::isShared).flatMap { source ->
            val target = preferred.getValue(source)
            spellings.getValue(source).filter { it != target && isTold(it, source, target) }.map { it to target }
        }.groupBy({ it.first }) { it.second }.filterValues { it.distinct().size == 1 }.mapValues { it.value.first() }
        val replaced = withoutClashes(met, ::isOtherName)
        val names = own.values + own.keys.map(preferred::getValue)
        return NameSpellings(
            replaced,
            names.filterTo(LinkedHashSet()) { name ->
                name !in replaced && replaced.keys.any { it in name }
            },
            own.filter { (source, spelling) ->
                val target = preferred.getValue(source)
                target != spelling && !isShared(source) && !isOtherName(target)
            }.mapValues { preferred.getValue(it.key) },
        )
    }

    // Whether [spelling] can only mean [source] here, and is told apart from an ordinary word
    private fun isTold(spelling: String, source: String, target: String): Boolean {
        if (spelling.length < GlossaryTerm.MIN_SOURCE || isOrdinary(spelling) || isOrdinary(target)) return false
        val named = sourcesOf[spelling] ?: return own.keys.none { it != source && preferred[it] == spelling }
        return named.all { preferred[it] == target }
    }

    // Whether [spelling] is this member's for a name the group spells otherwise
    private fun isOtherName(spelling: String) = sourcesOf[spelling].orEmpty().any { preferred[it] != spelling }

    // Whether [source] and another name this member tells apart would both take one spelling, which no member gives both
    private fun isShared(source: String): Boolean {
        val target = preferred.getValue(source)
        return own.any { (other, spelling) ->
            spelling != own[source] && preferred[other] == target &&
                group.none { it[source] == target && it[other] == target }
        }
    }
}

// [swaps] less each into a spelling that [isOtherName] and is not itself swapped, or two names would read as one
private fun withoutClashes(swaps: Map<String, String>, isOtherName: (String) -> Boolean): Map<String, String> {
    var left = swaps
    while (true) {
        val next = left.filterValues { it in left || !isOtherName(it) }
        if (next.size == left.size) return next
        left = next
    }
}

private fun isWordOf(name: String, text: String): Boolean {
    val word = name.lowercase()
    if (word == name || name.any(Char::isWhitespace) || word !in text) return false
    return Regex("(?<![\\p{L}\\p{N}])${Regex.escape(word)}(?![\\p{L}\\p{N}])").containsMatchIn(text)
}

// Lower case in a script that has it, or a word that opens a sentence as often as it names someone: a balloon is judged
// alone, with no other text to tell "So what?" from a name
private fun isOrdinary(spelling: String) =
    (spelling == spelling.lowercase() && spelling != spelling.uppercase()) || spelling in OPENERS

private val OPENERS = (
    "Will May Mark Grant Hope An As At If In Is It Me My No Of On Or So To Up Us We Be By Do Go He Hi Ha Ah Eh Oh Uh " +
        "The And But For Not Now One Who Why How Yes You Her His Him She All Any Are Can Did Get Had Has Let New Old " +
        "Our Out See Was Way"
    ).split(" ").toSet()
