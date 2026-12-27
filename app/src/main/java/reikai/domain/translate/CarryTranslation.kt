package reikai.domain.translate

import dev.zacsweers.metro.Inject
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType

/**
 * Adds one series' glossary and its own translation settings to another's, for both content types, as its
 * character sheet is carried: a migration under its notes option, and a local Combine. Both announce once committed,
 * so a reader open on [to] translates again.
 */
@Inject
class CarryTranslation(
    private val glossary: GlossaryRepository,
    private val settings: EntryTranslationSettingsRepository,
    private val preferences: TranslationPreferences,
) {
    suspend fun await(from: EntryId, to: EntryId) {
        val terms = glossary.terms(from.storedType, from.rawId)
        // carryGlossary keeps what the other series has, as a restore does
        if (terms.isNotEmpty()) glossary.carry(to.storedType, to.rawId, terms, preferences.targetOrDevice())
        // The series' epoch stays its own, since it keys that series' units; a chapter's own epoch and fix went with it
        // in the regroup
        val own = settings.settingsOf(from.storedType, listOf(from.rawId))[from.rawId] ?: return
        settings.restore(to.storedType, to.rawId, own.carried())
    }

    /** Which of [ids] have a glossary or settings of their own for [await] to carry, in one read of each. */
    suspend fun entriesWithAny(type: StoredType, ids: Collection<Long>): Set<Long> {
        val none = EntryTranslationSettings()
        val withSettings = settings.settingsOf(type, ids).filterValues { own ->
            // The addresses a local move left are for finding old answers, nothing the user set
            own.carried().copy(chapterKeyedAs = emptyMap(), chapterKeyedEpochs = emptyMap()) != none
        }
        return glossary.termsOf(type, ids).filterValues { it.isNotEmpty() }.keys + withSettings.keys
    }

    private fun EntryTranslationSettings.carried() =
        copy(epoch = null, chapterEpochs = emptyMap(), chapterFix = emptyMap())
}
