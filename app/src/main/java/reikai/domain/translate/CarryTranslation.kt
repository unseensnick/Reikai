package reikai.domain.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType

/**
 * Adds one series' glossary and its own translation settings to another's, for both content types, as its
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
    private val settings: EntryTranslationSettingsRepository,
) : CarryTranslation {

    override suspend fun await(from: EntryId, to: EntryId) {
        val terms = glossary.terms(from.storedType, from.rawId)
        // carryGlossary keeps what the other series has, as a restore does
        if (terms.isNotEmpty()) glossary.carry(to.storedType, to.rawId, terms)
        // Settings only between series of one type, whose rows hold them; the epochs and chapter fixes stay the
        // other series' own, since they key that series' units and chapters, not these
        if (from.storedType != to.storedType) return
        val own = settings.settingsOf(from.storedType, listOf(from.rawId))[from.rawId] ?: return
        settings.restore(
            to.storedType,
            to.rawId,
            own.copy(epoch = null, chapterEpochs = emptyMap(), chapterFix = emptyMap()),
        )
    }
}
