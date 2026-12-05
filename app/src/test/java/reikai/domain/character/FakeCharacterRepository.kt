package reikai.domain.character

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import reikai.domain.library.StoredType

/** One entry's sheet in memory; [beforeWrite] runs ahead of every insert and update, to hold one up. A read
 *  answers for [owner] alone when one is given, so a test can tell which entry's sheet was read. */
class FakeCharacterRepository(
    initial: CharacterSheet = CharacterSheet.EMPTY,
    private val owner: Long? = null,
) : CharacterRepository {

    val stored = MutableStateFlow(initial)
    var beforeWrite: suspend () -> Unit = {}
    private var nextId = (initial.characters.maxOfOrNull { it.id } ?: 0) + 1

    override fun sheet(type: StoredType, entryId: Long): Flow<CharacterSheet> = stored

    override suspend fun getSheets(type: StoredType, entryIds: Collection<Long>) =
        entryIds.filter { owner == null || it == owner }
            .associateWith { stored.value }
            .filterValues { it.characters.isNotEmpty() }

    override suspend fun entriesWithSheet(type: StoredType, entryIds: Collection<Long>) = getSheets(type, entryIds).keys

    override suspend fun insert(type: StoredType, entryId: Long, text: CharacterText): Long {
        beforeWrite()
        val id = nextId++
        stored.update {
            it.copy(
                characters =
                it.characters + SheetCharacter(id, text.name, text.aliases, text.description),
            )
        }
        return id
    }

    override suspend fun update(type: StoredType, id: Long, text: CharacterText) {
        beforeWrite()
        stored.update { sheet ->
            sheet.copy(
                characters = sheet.characters.map {
                    if (it.id == id) SheetCharacter(id, text.name, text.aliases, text.description) else it
                },
            )
        }
    }

    override suspend fun delete(type: StoredType, id: Long) = stored.update { sheet ->
        CharacterSheet(
            sheet.characters.filter { it.id != id },
            sheet.relations.filter { it.fromId != id && it.toId != id },
        )
    }

    override suspend fun setRelation(
        type: StoredType,
        fromId: Long,
        toId: Long,
        label: String,
        replacing: SheetRelation?,
    ) =
        stored.update { sheet ->
            val kept = sheet.relations.filter { it != replacing }
            sheet.copy(relations = (kept + SheetRelation(fromId, toId, label)).distinct())
        }

    override suspend fun deleteRelation(type: StoredType, fromId: Long, toId: Long, label: String) =
        stored.update { it.copy(relations = it.relations - SheetRelation(fromId, toId, label)) }

    val carried = mutableListOf<Pair<Long, PortableSheet>>()

    override suspend fun carry(type: StoredType, entryId: Long, from: PortableSheet) {
        carried += entryId to from
    }

    val characters get() = stored.value.characters
}
