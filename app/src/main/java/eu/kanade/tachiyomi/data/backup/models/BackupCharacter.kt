// A series' character sheet, carried on BackupManga and BackupNovel alike at 709. A relation rides on the
// character it was written on and names the other end by its position in the series' list.
package eu.kanade.tachiyomi.data.backup.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber
import reikai.domain.character.CharacterText
import reikai.domain.character.PortableRelation
import reikai.domain.character.PortableSheet

@Serializable
class BackupCharacter(
    @ProtoNumber(1) var name: String,
    @ProtoNumber(2) var aliases: String = "",
    @ProtoNumber(3) var description: String = "",
    @ProtoNumber(4) var relations: List<BackupCharacterRelation> = emptyList(),
)

@Serializable
class BackupCharacterRelation(
    @ProtoNumber(1) var to: Int,
    @ProtoNumber(2) var label: String,
)

/** The sheet a series carries, on BackupManga and BackupNovel alike at 709. */
interface BackupCharacterFields {
    var characters: List<BackupCharacter>
}

fun PortableSheet.toBackup(): List<BackupCharacter> {
    val relationsByFrom = relations.groupBy { it.from }
    return characters.mapIndexed { index, it ->
        BackupCharacter(
            it.name,
            it.aliases,
            it.description,
            relationsByFrom[index].orEmpty().map { relation -> BackupCharacterRelation(relation.to, relation.label) },
        )
    }
}

fun List<BackupCharacter>.toPortable() = PortableSheet(
    map { CharacterText(it.name, it.aliases, it.description) },
    flatMapIndexed { index, it ->
        it.relations.map { relation -> PortableRelation(index, relation.to, relation.label) }
    },
)
