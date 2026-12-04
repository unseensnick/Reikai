package reikai.data.character

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import reikai.domain.character.CarriedCharacter
import reikai.domain.character.CharacterRepository
import reikai.domain.character.CharacterSheet
import reikai.domain.character.CharacterText
import reikai.domain.character.PortableSheet
import reikai.domain.character.SheetCharacter
import reikai.domain.character.SheetRelation
import reikai.domain.character.carrySheet
import reikai.domain.character.characterNameKey
import reikai.domain.library.StoredType
import tachiyomi.data.Database
import tachiyomi.data.subscribeToList

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class CharacterRepositoryImpl(
    private val database: Database,
) : CharacterRepository {

    private val queries = database.character_sheetQueries

    private val toCharacter = { entryId: Long, id: Long, name: String, aliases: String, description: String ->
        entryId to SheetCharacter(id, name, aliases, description)
    }

    private val toRelation = { entryId: Long, fromId: Long, toId: Long, label: String ->
        entryId to SheetRelation(fromId, toId, label)
    }

    private fun charactersQuery(type: StoredType, entryIds: Collection<Long>) = when (type) {
        StoredType.MANGA -> queries.mangaCharacters(entryIds, toCharacter)
        StoredType.NOVELS -> queries.novelCharacters(entryIds, toCharacter)
    }

    private fun relationsQuery(type: StoredType, entryIds: Collection<Long>) = when (type) {
        StoredType.MANGA -> queries.mangaRelations(entryIds, toRelation)
        StoredType.NOVELS -> queries.novelRelations(entryIds, toRelation)
    }

    override fun sheet(type: StoredType, entryId: Long): Flow<CharacterSheet> = combine(
        charactersQuery(type, listOf(entryId)).subscribeToList(),
        relationsQuery(type, listOf(entryId)).subscribeToList(),
    ) { characters, relations -> CharacterSheet(characters.map { it.second }, relations.map { it.second }) }

    override suspend fun getSheets(type: StoredType, entryIds: Collection<Long>): Map<Long, CharacterSheet> {
        if (entryIds.isEmpty()) return emptyMap()
        val characters = charactersQuery(type, entryIds).awaitAsList().groupBy({ it.first }, { it.second })
        val relations = relationsQuery(type, entryIds).awaitAsList().groupBy({ it.first }, { it.second })
        return characters.mapValues { (entryId, list) -> CharacterSheet(list, relations[entryId].orEmpty()) }
    }

    override suspend fun entriesWithSheet(type: StoredType, entryIds: Collection<Long>): Set<Long> {
        if (entryIds.isEmpty()) return emptySet()
        return when (type) {
            StoredType.MANGA -> queries.mangaEntriesWithCharacters(entryIds)
            StoredType.NOVELS -> queries.novelEntriesWithCharacters(entryIds)
        }.awaitAsList().toSet()
    }

    override suspend fun insert(type: StoredType, entryId: Long, text: CharacterText): Long =
        database.transactionWithResult { insertCharacter(type, entryId, text) }

    private suspend fun insertCharacter(type: StoredType, entryId: Long, text: CharacterText): Long {
        val key = characterNameKey(text.name)
        when (type) {
            StoredType.MANGA -> queries.insertManga(entryId, text.name, key, text.aliases, text.description)
            StoredType.NOVELS -> queries.insertNovel(entryId, text.name, key, text.aliases, text.description)
        }
        return queries.selectLastInsertedRowId().awaitAsOne()
    }

    override suspend fun update(type: StoredType, id: Long, text: CharacterText) {
        val key = characterNameKey(text.name)
        when (type) {
            StoredType.MANGA -> queries.updateManga(text.name, key, text.aliases, text.description, id)
            StoredType.NOVELS -> queries.updateNovel(text.name, key, text.aliases, text.description, id)
        }
    }

    override suspend fun delete(type: StoredType, id: Long) {
        when (type) {
            StoredType.MANGA -> queries.deleteManga(id)
            StoredType.NOVELS -> queries.deleteNovel(id)
        }
    }

    override suspend fun setRelation(type: StoredType, fromId: Long, toId: Long, label: String, replacing: String?) {
        database.transaction {
            if (replacing != null) deleteRelation(type, fromId, toId, replacing)
            insertRelation(type, fromId, toId, label)
        }
    }

    private suspend fun insertRelation(type: StoredType, fromId: Long, toId: Long, label: String) {
        when (type) {
            StoredType.MANGA -> queries.insertMangaRelation(fromId, toId, label)
            StoredType.NOVELS -> queries.insertNovelRelation(fromId, toId, label)
        }
    }

    override suspend fun deleteRelation(type: StoredType, fromId: Long, toId: Long, label: String) {
        when (type) {
            StoredType.MANGA -> queries.deleteMangaRelation(fromId, toId, label)
            StoredType.NOVELS -> queries.deleteNovelRelation(fromId, toId, label)
        }
    }

    override suspend fun carry(type: StoredType, entryId: Long, from: PortableSheet) {
        if (from.characters.isEmpty()) return
        database.transaction {
            val into = charactersQuery(type, listOf(entryId)).awaitAsList().map { it.second }
            val carry = carrySheet(from, into)
            val addedIds = carry.added.map { insertCharacter(type, entryId, it) }
            fun idOf(character: CarriedCharacter) = when (character) {
                is CarriedCharacter.Existing -> character.id
                is CarriedCharacter.Added -> addedIds[character.index]
            }
            carry.relations.forEach { insertRelation(type, idOf(it.from), idOf(it.to), it.label) }
        }
    }
}
