package reikai.domain.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType

/**
 * Adds one series' glossary, and a novel's own translation settings, to another's, for both content types, as its
 * character sheet is carried: a migration under its notes option, and a local Combine.
 */
interface CarryTranslation {
    suspend fun await(from: EntryId, to: EntryId)

    /** For a migration or Combine built without translation. */
    object None : CarryTranslation {
        override suspend fun await(from: EntryId, to: EntryId) = Unit
    }
}

@Inject
@ContributesBinding(AppScope::class)
class GlossaryAndSettingsCarry(
    private val glossary: GlossaryRepository,
    private val settings: NovelTranslationSettingsRepository,
) : CarryTranslation {

    override suspend fun await(from: EntryId, to: EntryId) {
        val terms = glossary.terms(from.storedType, from.rawId)
        // carryGlossary keeps what the other series has, as a restore does
        if (terms.isNotEmpty()) glossary.carry(to.storedType, to.rawId, terms)
        if (from is EntryId.Novel && to is EntryId.Novel) {
            // The epochs stay the other novel's own: they key that novel's units, not these
            val own = settings.settingsOf(listOf(from.rawId))[from.rawId] ?: return
            settings.restore(to.rawId, own.copy(epoch = null, chapterEpochs = emptyMap()))
        }
    }
}
