package reikai.data.backup

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.backup.models.BackupGlossaryFields
import eu.kanade.tachiyomi.data.backup.models.BackupTranslationSettingsFields
import eu.kanade.tachiyomi.data.backup.models.toBackup
import reikai.domain.library.StoredType
import reikai.domain.translate.EntryTranslationSettingsRepository
import reikai.domain.translate.GlossaryRepository
import reikai.translate.SeriesTranslationSettings
import reikai.translate.TranslatedSeries

/** A series' translation glossary and its own translation settings in a backup, both content types. */
@Inject
class TranslationBackup(
    private val glossary: GlossaryRepository,
    private val settings: EntryTranslationSettingsRepository,
    private val series: SeriesTranslationSettings,
) {
    /** Writes each entry's glossary, read in one query for the chunk. */
    suspend fun <E, B : BackupGlossaryFields> writeGlossary(
        batch: List<Pair<E, B>>,
        type: StoredType,
        idOf: (E) -> Long,
    ) {
        val terms = glossary.termsOf(type, batch.map { idOf(it.first) })
        batch.forEach { (entry, backup) ->
            terms[idOf(entry)]?.let {
                backup.glossary =
                    it.map { term -> term.toBackup() }
            }
        }
    }

    /** Writes each entry's own translation settings, read in one query for the chunk. */
    suspend fun <E, B : BackupTranslationSettingsFields> writeSettings(
        batch: List<Pair<E, B>>,
        type: StoredType,
        idOf: (E) -> Long,
    ) {
        val stored = settings.settingsOf(type, batch.map { idOf(it.first) })
        batch.forEach { (entry, backup) -> backup.translationSettings = stored[idOf(entry)]?.toBackup() }
    }

    /** Adds the backup's glossary to the restored entry's, keeping what the device has (`carryGlossary`). */
    suspend fun restoreGlossary(backup: BackupGlossaryFields, type: StoredType, entryId: Long) {
        if (backup.glossary.isNotEmpty()) glossary.carry(type, entryId, backup.glossary.map { it.toTerm() })
    }

    /** Fills what the device has not set for the restored [owner] from the backup's settings, its folder's epochs too. */
    suspend fun restoreSettings(backup: BackupTranslationSettingsFields, owner: TranslatedSeries) {
        backup.translationSettings?.let { series.restore(owner, it.toSettings()) }
    }
}
