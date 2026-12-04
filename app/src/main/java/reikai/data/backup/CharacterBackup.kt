package reikai.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupCharacterFields
import eu.kanade.tachiyomi.data.backup.models.toBackup
import eu.kanade.tachiyomi.data.backup.models.toPortable
import reikai.domain.character.CharacterRepository
import reikai.domain.library.StoredType

/** Writes each entry's character sheet, both content types, read in one query per table for the chunk. */
suspend fun <E, B : BackupCharacterFields> List<Pair<E, B>>.writeCharacters(
    type: StoredType,
    characters: CharacterRepository,
    idOf: (E) -> Long,
) {
    val sheets = characters.getSheets(type, map { idOf(it.first) })
    forEach { (entry, backup) -> sheets[idOf(entry)]?.let { backup.characters = it.toPortable().toBackup() } }
}

/** Adds the backup's sheet to the restored entry's, keeping what the device has (the carry kernel). */
suspend fun BackupCharacterFields.restoreCharacters(type: StoredType, repository: CharacterRepository, entryId: Long) {
    if (characters.isNotEmpty()) repository.carry(type, entryId, characters.toPortable())
}
