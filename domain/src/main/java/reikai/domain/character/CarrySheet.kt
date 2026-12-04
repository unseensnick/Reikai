package reikai.domain.character

/** A character a carry relies on: one the sheet has, or the [index]-th one it adds. */
sealed interface CarriedCharacter {
    data class Existing(val id: Long) : CarriedCharacter

    data class Added(val index: Int) : CarriedCharacter
}

data class CarriedRelation(val from: CarriedCharacter, val to: CarriedCharacter, val label: String)

/** What a carry writes: the characters to add, then the relations between what is there afterwards. */
data class SheetCarry(val added: List<CharacterText>, val relations: List<CarriedRelation>)

/**
 * The one way characters move between entries (restore, migration, Combine). The i-th character of [from]
 * with a name key matches the i-th of [into] with that key by id, so two characters named Leon stay two; a
 * match is kept as it is and the rest are added. A relation is carried when both its ends resolve to two
 * different characters. [from] may be a backup, so a blank name and a relation pointing nowhere are skipped.
 */
fun carrySheet(from: PortableSheet, into: List<SheetCharacter>): SheetCarry {
    val existingByKey = into.sortedBy { it.id }.groupBy { characterNameKey(it.name) }
    val seen = mutableMapOf<String, Int>()
    val added = mutableListOf<CharacterText>()
    val resolved = from.characters.map { character ->
        val key = characterNameKey(character.name)
        if (key.isEmpty()) return@map null
        val occurrence = seen.getOrDefault(key, 0)
        seen[key] = occurrence + 1
        existingByKey[key]?.getOrNull(occurrence)?.let { CarriedCharacter.Existing(it.id) }
            ?: CarriedCharacter.Added(added.size).also { added += character }
    }
    val relations = from.relations.mapNotNull { relation ->
        val fromEnd = resolved.getOrNull(relation.from) ?: return@mapNotNull null
        val toEnd = resolved.getOrNull(relation.to) ?: return@mapNotNull null
        if (fromEnd == toEnd) null else CarriedRelation(fromEnd, toEnd, relation.label)
    }
    return SheetCarry(added, relations)
}
