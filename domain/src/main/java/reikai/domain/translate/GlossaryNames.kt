package reikai.domain.translate

import reikai.domain.chapter.editDistance
import reikai.domain.character.CharacterText
import reikai.domain.character.characterNameKey
import kotlin.math.abs

/** The uses a glossary name applies to, as the bits of [GlossaryTerm.uses]; null there applies it to all. */
object GlossaryUses {
    /** Swapped in before a translation, and listed to an AI engine. */
    const val SWAP = 1

    /** Kept exactly by the English fix. */
    const val KEEP = 2

    /** Respelled in text already in the reading language: a novel read as it is, a cleaned page's English. */
    const val SHOWN = 4

    const val ALL = SWAP or KEEP or SHOWN

    /** Whether [uses] hold [use]; null holds every use. */
    fun has(uses: Int?, use: Int): Boolean = uses == null || uses and use != 0

    /** [uses] with [use] turned [on], null where that leaves every use on. */
    fun with(uses: Int?, use: Int, on: Boolean): Int? {
        val bits = (uses ?: ALL).let { if (on) it or use else it and use.inv() }
        return bits.takeIf { it != ALL }
    }
}

/** Whether the entry applies to [use], one of [GlossaryUses]' bits. */
fun GlossaryTerm.appliesTo(use: Int): Boolean = GlossaryUses.has(uses, use)

/**
 * A name: every glossary entry spelled [target], each a spelling it matches (an original-language term, a
 * scanlation's variant). Kind and uses are the name's, though each entry stores its own.
 */
data class GlossaryName(val target: String, val spellings: List<GlossaryTerm>) {
    val kind: String get() = spellings.firstOrNull { it.kind.isNotBlank() }?.kind.orEmpty()

    /**
     * The uses every one of its entries has, null for all. Where they differ this is less than all, so all can still be
     * picked for the whole name.
     */
    val uses: Int? get() = spellings.fold(GlossaryUses.ALL) { shared, term ->
        shared and (term.uses ?: GlossaryUses.ALL)
    }
        .takeIf { it != GlossaryUses.ALL }
}

/** [terms] as names, one per target spelling, each spelling and each name in alphabetical order. */
fun glossaryNames(terms: List<GlossaryTerm>): List<GlossaryName> = terms
    .groupBy { it.target.trim() }
    .map { (target, spellings) -> GlossaryName(target, spellings.sortedBy { it.source.lowercase() }) }
    .sortedBy { it.target.lowercase() }

/** What to write for an edit of a name: the entries to put and the source terms to delete. */
data class NameEdit(val put: List<GlossaryTerm>, val delete: List<String>)

/**
 * [old] (null for a new name) saved as [target] with [sources] as its spellings, those in [locked] locked. A spelling
 * keeps its own kind and uses unless the name's changed, so a save that changes nothing leaves a learned name learned;
 * a new one takes the name's. A spelling another name holds moves here, since an entry is keyed by its source term;
 * one too short for the swap is dropped.
 */
fun editName(
    old: GlossaryName?,
    target: String,
    kind: String,
    uses: Int?,
    sources: List<String>,
    locked: Set<String>,
): NameEdit {
    val held = old?.spellings.orEmpty().associateBy { it.source }
    val kindChanged = kind.trim() != old?.kind
    val usesChanged = old == null || uses != old.uses
    val kept = sources.map { it.trim() }.filter { it.length >= GlossaryTerm.MIN_SOURCE }.distinct()
    val put = kept.map { source ->
        val before = held[source]
        GlossaryTerm(
            source,
            target.trim(),
            if (before == null || kindChanged) kind.trim() else before.kind,
            locked = source in locked,
            uses = if (before == null || usesChanged) uses else before.uses,
        ).savedOver(before)
    }
    return NameEdit(put, held.keys.filter { it !in kept })
}

/** The entries of [from] spelled as [into] and taking its kind; each keeps its own uses. */
fun mergeNames(into: GlossaryName, from: List<GlossaryName>): List<GlossaryTerm> =
    from.filter { it.target != into.target }.flatMap { name ->
        name.spellings.map { it.copy(target = into.target, kind = into.kind).savedOver(it) }
    }

/** A learned name [from] that looks like the user's own name [into], offered as a merge. */
data class MergeProposal(val from: GlossaryName, val into: GlossaryName)

/**
 * Each name only an AI engine learned that looks like one of the user's own of the same kind, its spelling within
 * two letters (case ignored, so one differing only by case too, at most a third of the shorter), paired with the closest. A learned name the user locked
 * is theirs, so Keep apart locks it and it is never proposed again.
 */
fun mergeProposals(terms: List<GlossaryTerm>): List<MergeProposal> {
    val names = glossaryNames(terms)
    val own = names.filter { name -> name.spellings.any { it.isUsers } }
    return names.filter { name -> name.spellings.none { it.isUsers } }.mapNotNull { learned ->
        own.filter { it.kind.equals(learned.kind, ignoreCase = true) }
            // A length apart by more than the distance allowed can never come within it
            .filter { abs(it.target.length - learned.target.length) <= 2 }
            .map { it to editDistance(it.target.lowercase(), learned.target.lowercase()) }
            .filter { (into, distance) ->
                distance <= 2 && distance * 3 <= minOf(into.target.length, learned.target.length)
            }
            .minByOrNull { it.second }
            ?.let { MergeProposal(learned, it.first) }
    }
}

/**
 * Each name only an AI engine learned as a character that [sheet] does not hold yet, by its name or another name, nor
 * one the user turned down ([dismissed], by spelling), to offer to the series' character sheet.
 */
fun characterOffers(terms: List<GlossaryTerm>, sheet: List<CharacterText>, dismissed: Set<String>): List<GlossaryName> {
    val held = sheet.flatMap { listOf(it.name) + it.aliases.lines() }.map(::characterNameKey).filterTo(HashSet()) {
        it.isNotEmpty()
    }
    return glossaryNames(terms).filter { name ->
        name.kind.equals(CHARACTER_KIND, ignoreCase = true) &&
            name.spellings.none { it.isUsers } &&
            name.target !in dismissed &&
            (listOf(name.target) + name.spellings.map { it.source }).none { characterNameKey(it) in held }
    }
}

/** [this] as a character sheet entry: its spelling, with each spelling it matches as another name. */
fun GlossaryName.asCharacter() = CharacterText(target, spellings.joinToString("\n") { it.source }, "")

/** The kind an AI engine gives a person's name (`AiEngine`'s contract). */
const val CHARACTER_KIND = "character"

/**
 * A line a name per name, `Leon = Reon, Lion, レオン; kind=character; uses=1; locked=Reon`, the target spelling first,
 * then its kind, its uses and its locked spellings, each left out when there is none; spellings of one name that differ
 * in kind or uses take a line each, so each comes back as it was. `=`, `,`, `;` and `\` in a name are escaped with
 * `\`, so a name holding one reads back whole.
 */
fun exportNames(terms: List<GlossaryTerm>): String = glossaryNames(terms).flatMap { name ->
    name.spellings.groupBy { it.kind.trim() to it.uses }.map { (shared, spellings) ->
        val (kind, uses) = shared
        val tail = listOfNotNull(
            kind.takeIf { it.isNotEmpty() }?.let { "$KIND=${escaped(it)}" },
            uses?.let { "$USES=$it" },
            spellings.filter { it.locked }.takeIf { it.isNotEmpty() }
                ?.let { locked -> "$LOCKED=" + locked.joinToString(", ") { escaped(it.source) } },
        )
        escaped(name.target) + " = " + spellings.joinToString(", ") { escaped(it.source) } +
            tail.joinToString("") { "; $it" }
    }
}.joinToString("\n")

/**
 * The entries a text in [exportNames]' shape asks for, over [existing]: a spelling already there keeps its kind,
 * uses and lock and takes the line's target; a new one takes the line's. A line without `=` or without a target is
 * skipped. Text after a `;` that is no field holds more spellings, as a hand-typed list may use either; a spelling
 * equal to its target is kept, a name kept as written. An export from before the escapes reads the same unless a name
 * in it held a `;` or a `\`.
 */
fun importNames(text: String, existing: List<GlossaryTerm>): List<GlossaryTerm> {
    val held = existing.associateBy { it.source }
    return text.lines().flatMap { line ->
        val sides = unescapedSplit(line, '=', limit = 2)
        val target = sides.first().let(::unescaped).trim()
        if (sides.size < 2 || target.isEmpty()) return@flatMap emptyList()
        val (fieldParts, listParts) = unescapedSplit(sides[1], ';').withIndex().partition { (i, part) ->
            i > 0 && unescapedSplit(part, '=', limit = 2).first().trim() in FIELDS
        }
        val fields = fieldParts.associate { (_, field) ->
            unescapedSplit(field, '=', limit = 2).let { it.first().trim() to it.getOrNull(1).orEmpty() }
        }
        val locked = fields[LOCKED]?.let(::sourcesIn).orEmpty().toSet()
        listParts.flatMap { sourcesIn(it.value) }
            .filter { it.length >= GlossaryTerm.MIN_SOURCE }
            .map { source ->
                val before = held[source]
                val new = GlossaryTerm(
                    source,
                    target,
                    kind = fields[KIND]?.let(::unescaped)?.trim().orEmpty(),
                    locked = source in locked,
                    // Bits no use has dropped, and every use as null, as the editor stores them
                    uses = fields[USES]?.trim()?.toIntOrNull()
                        ?.let { (it and GlossaryUses.ALL).takeIf { bits -> bits != GlossaryUses.ALL } },
                )
                (before ?: new).copy(target = target).savedOver(before)
            }
    }.mapNotNull { it.asStored() }.distinctBy { it.source }
}

private const val KIND = "kind"
private const val USES = "uses"
private const val LOCKED = "locked"
private val FIELDS = setOf(KIND, USES, LOCKED)
private const val ESCAPE = '\\'

private fun escaped(text: String) = buildString {
    text.forEach {
        if (it == ESCAPE || it == '=' || it == ',' || it == ';') append(ESCAPE)
        append(it)
    }
}

private fun unescaped(text: String) = buildString {
    var escaping = false
    text.forEach { c ->
        if (!escaping && c == ESCAPE) escaping = true else append(c).also { escaping = false }
    }
}

// Split before unescaping, so an escaped comma stays inside its spelling
private fun sourcesIn(list: String) = unescapedSplit(list, ',').map { unescaped(it).trim() }

/** [text] split at each [at] no escape stands before, at most into [limit] parts, each still escaped. */
private fun unescapedSplit(text: String, at: Char, limit: Int = Int.MAX_VALUE): List<String> {
    val parts = mutableListOf<String>()
    val part = StringBuilder()
    var escaping = false
    text.forEach { c ->
        when {
            escaping -> part.append(c).also { escaping = false }
            c == ESCAPE -> part.append(c).also { escaping = true }
            c == at && parts.size < limit - 1 -> parts += part.toString().also { part.clear() }
            else -> part.append(c)
        }
    }
    return parts + part.toString()
}

/**
 * This edit of [old] as stored: a learned name stays learned only while the user changed nothing of it, so an edit
 * makes it the user's own, which a carry or a restore then keeps.
 */
fun GlossaryTerm.savedOver(old: GlossaryTerm?): GlossaryTerm = copy(
    learned = old?.learned == true && old.source == source && old.target == target && old.kind == kind &&
        old.uses == uses,
)
