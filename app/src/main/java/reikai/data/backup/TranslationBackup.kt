package reikai.data.backup

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.backup.models.BackupTranslationFields
import eu.kanade.tachiyomi.data.backup.models.toBackup
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.EntryTranslationSettingsRepository
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.TranslationPreferences
import reikai.translate.SeriesTranslationSettings
import reikai.translate.TranslatedSeries

/** A series' translation glossary and its own translation settings in a backup, both content types. */
@Inject
class TranslationBackup(
    private val glossary: GlossaryRepository,
    private val settings: EntryTranslationSettingsRepository,
    private val series: SeriesTranslationSettings,
    private val preferences: TranslationPreferences,
) {
    /** Writes each entry's glossary and own translation settings, each read in one query for the chunk. */
    suspend fun <E, B : BackupTranslationFields> write(batch: List<Pair<E, B>>, type: StoredType, idOf: (E) -> Long) {
        val ids = batch.map { idOf(it.first) }
        val terms = glossary.termsOf(type, ids)
        val stored = settings.settingsOf(type, ids)
        val behind = settings.foldersBehind(type, ids)
        batch.forEach { (entry, backup) ->
            val id = idOf(entry)
            terms[id]?.let { backup.glossary = it.map { term -> term.toBackup() } }
            backup.translationSettings = stored[id]?.toBackup(folderBehind = id in behind)
        }
    }

    /** Whether [backup] carries anything for [restore] to bring back. */
    fun carries(backup: BackupTranslationFields) = backup.glossary.isNotEmpty() || backup.translationSettings != null

    /**
     * Brings [backup]'s glossary and settings back onto the restored [owner], keeping what the device has: the
     * glossary is added to (`carryGlossary`), and only the settings the device has not set are filled; its epochs only
     * find answers its storage folder kept before keys were made from what is sent.
     */
    suspend fun restore(backup: BackupTranslationFields, owner: TranslatedSeries) {
        val type = owner.series.storedType
        val id = owner.series.rawId
        // A learned name of an older backup names no language, so it takes the one read in, the restored setting
        if (backup.glossary.isNotEmpty()) {
            glossary.carry(type, id, backup.glossary.map { it.toTerm() }, preferences.targetOrDevice())
        }
        backup.translationSettings?.let {
            series.restore(owner, withImprovePromptApart(it.toSettings()), folderBehind = it.folderBehind)
        }
    }

    // A backup from before field 9 kept the Improve English wording in the prompt, as the database did
    private fun withImprovePromptApart(settings: EntryTranslationSettings): EntryTranslationSettings {
        val isRewrite = preferences.prompts().get().any { it.id == settings.promptId && it.rewrite }
        if (settings.improvePromptId != null || !isRewrite) return settings
        return settings.copy(promptId = null, improvePromptId = settings.promptId)
    }
}
