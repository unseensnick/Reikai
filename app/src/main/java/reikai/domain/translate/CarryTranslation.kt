package reikai.domain.translate

import dev.zacsweers.metro.Inject
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType

/**
 * Adds one series' glossary and its own translation settings to another's, for both content types, as its
 * character sheet is carried: a migration under its notes option, and a local Combine. Both announce once committed,
 * so a reader open on [to] translates again.
 */
@Inject
class CarryTranslation(
    private val glossary: GlossaryRepository,
    private val settings: EntryTranslationSettingsRepository,
) {
    suspend fun await(from: EntryId, to: EntryId) {
        val terms = glossary.terms(from.storedType, from.rawId)
        // carryGlossary keeps what the other series has, as a restore does
        if (terms.isNotEmpty()) glossary.carry(to.storedType, to.rawId, terms)
        // The epochs and chapter fixes stay the other series' own, since they key that series' units and chapters
        val own = settings.settingsOf(from.storedType, listOf(from.rawId))[from.rawId] ?: return
        settings.restore(
            to.storedType,
            to.rawId,
            own.copy(epoch = null, chapterEpochs = emptyMap(), chapterFix = emptyMap()),
        )
    }
}
