package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import reikai.domain.library.StoredType
import reikai.domain.local.MovedChapter
import reikai.domain.local.MovedChapterFiles
import reikai.domain.translate.EntryTranslationSettingsRepository

/**
 * A local chapter's stored translation, carried wherever a local move takes its rows (Combine, Organize files,
 * Relink, their Undo), for both types: the storage folder finds it by its series' address and its own. Through
 * [TranslationStorage], so a carry and a delete of the same chapter never meet half made, and a run translating a
 * chapter carried is stopped, as a delete stops it, so it plans again where the chapter landed.
 */
@Inject
@ContributesBinding(AppScope::class)
class TranslationMoveCarry(
    private val storage: TranslationStorage,
    private val settings: SeriesTranslationSettings,
    private val translator: ChapterTranslator,
    private val runs: TranslationRun,
) : MovedChapterFiles {
    override suspend fun carry(type: StoredType, moved: List<MovedChapter>) = storage.carry(type, moved) { reaches ->
        translator.stopCarried(reaches)
        runs.stop(reaches)
    }

    // As a lookup reads them, the folder's copy first unless the database marks it behind
    override suspend fun keyedEpochs(type: StoredType, owner: Long, address: String): ((String) -> String)? {
        val epochs = settings.legacyEpochs(TranslatedSeries.local(type, owner, address)) ?: return null
        return { url ->
            SeriesTranslationSettings.legacyEpochOf(epochs, url)
                ?: EntryTranslationSettingsRepository.RETIRED
        }
    }
}
