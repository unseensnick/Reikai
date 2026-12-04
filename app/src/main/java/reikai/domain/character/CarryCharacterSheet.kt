package reikai.domain.character

import dev.zacsweers.metro.Inject
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType

/**
 * Adds one series' character sheet to another's through [carrySheet], for both content types: a migration
 * under its notes option, and a local Combine or restore that takes a series out of the library.
 */
@Inject
class CarryCharacterSheet(private val repository: CharacterRepository) {

    suspend fun await(from: EntryId, to: EntryId) {
        val sheet = repository.getSheets(from.storedType, listOf(from.rawId))[from.rawId] ?: return
        repository.carry(to.storedType, to.rawId, sheet.toPortable())
    }
}
