package reikai.data.backup

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.backup.models.BackupGlossaryFields
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.toBackup
import reikai.domain.library.StoredType
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.NovelTranslationSettingsRepository

/** A series' translation glossary and a novel's own translation settings in a backup, both content types. */
@Inject
class TranslationBackup(
    private val glossary: GlossaryRepository,
    private val settings: NovelTranslationSettingsRepository,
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

    /** Writes each novel's own translation settings, read in one query for the chunk. */
    suspend fun <E> writeNovelSettings(batch: List<Pair<E, BackupNovel>>, idOf: (E) -> Long) {
        val stored = settings.settingsOf(batch.map { idOf(it.first) })
        batch.forEach { (entry, backup) -> backup.translationSettings = stored[idOf(entry)]?.toBackup() }
    }

    /** Adds the backup's glossary to the restored entry's, keeping what the device has (`carryGlossary`). */
    suspend fun restoreGlossary(backup: BackupGlossaryFields, type: StoredType, entryId: Long) {
        if (backup.glossary.isNotEmpty()) glossary.carry(type, entryId, backup.glossary.map { it.toTerm() })
    }

    /** Fills what the device has not set for the restored novel from the backup's settings. */
    suspend fun restoreNovelSettings(backup: BackupNovel, novelId: Long) {
        backup.translationSettings?.let { settings.restore(novelId, it.toSettings()) }
    }
}
