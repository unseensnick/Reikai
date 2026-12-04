package reikai.domain.character

import kotlinx.coroutines.flow.Flow
import reikai.domain.library.StoredType

/** One character of a series' sheet. It is its [id]: two characters may share a name. */
data class SheetCharacter(val id: Long, val name: String, val aliases: String, val description: String) {
    val text get() = CharacterText(name, aliases, description)
}

/** A relation written on [fromId] pointing at [toId]; [toId] shows it as a reverse line. */
data class SheetRelation(val fromId: Long, val toId: Long, val label: String)

data class CharacterSheet(val characters: List<SheetCharacter>, val relations: List<SheetRelation>) {
    /** The sheet in the shape [carrySheet] reads: characters in id order, relations as their positions. */
    fun toPortable(): PortableSheet {
        val ordered = characters.sortedBy { it.id }
        val position = ordered.withIndex().associate { (index, it) -> it.id to index }
        return PortableSheet(
            ordered.map { it.text },
            relations.mapNotNull { relation ->
                val from = position[relation.fromId] ?: return@mapNotNull null
                val to = position[relation.toId] ?: return@mapNotNull null
                PortableRelation(from, to, relation.label)
            },
        )
    }

    companion object {
        val EMPTY = CharacterSheet(emptyList(), emptyList())
    }
}

/** What a user writes for a character; [aliases] holds one name per line. */
data class CharacterText(val name: String, val aliases: String, val description: String)

/** A sheet with no ids, as a backup holds it: each relation names its two ends by position in [characters]. */
data class PortableSheet(val characters: List<CharacterText>, val relations: List<PortableRelation>)

data class PortableRelation(val from: Int, val to: Int, val label: String)

interface CharacterRepository {
    fun sheet(type: StoredType, entryId: Long): Flow<CharacterSheet>

    /** Each of [entryIds]' sheet, read in one query per table; an entry with no characters is absent. */
    suspend fun getSheets(type: StoredType, entryIds: Collection<Long>): Map<Long, CharacterSheet>

    suspend fun entriesWithSheet(type: StoredType, entryIds: Collection<Long>): Set<Long>

    suspend fun insert(type: StoredType, entryId: Long, text: CharacterText): Long

    suspend fun update(type: StoredType, id: Long, text: CharacterText)

    /** Deletes the character and every relation either way. */
    suspend fun delete(type: StoredType, id: Long)

    /** Writes a relation, replacing the one labelled [replacing] between the same two characters. */
    suspend fun setRelation(type: StoredType, fromId: Long, toId: Long, label: String, replacing: String?)

    suspend fun deleteRelation(type: StoredType, fromId: Long, toId: Long, label: String)

    /** Adds [from] to [entryId]'s sheet by [carrySheet], in one transaction. */
    suspend fun carry(type: StoredType, entryId: Long, from: PortableSheet)
}
